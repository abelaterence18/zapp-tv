"""Zapp Cloud Guide builder.

Runs on GitHub Actions a few times a day:
  1. reads the playlist's live channels (one login, from the PLAYLIST_URL secret)
  2. downloads the guides: the paid World + EU links first, then free guides for the countries the playlist has
  3. links every playlist channel to its guide (guide id -> exact name -> careful fuzzy name), like Zapp does on the box
  4. gives event channels ("EPL 01: 19:30 Man City vs Leeds") an entry made from their name
  5. writes one full file + one "changes since last version" file, encrypted with the group key
  6. publishes them atomically to the guide-feed branch (files are switched by a small latest.json written last)

Nothing secret is ever printed: the logs only hold counts.
"""
import base64
import gzip
import hashlib
import io
import json
import os
import pickle
import re
import shutil
import sqlite3
import subprocess
import sys
import time
import traceback
import zlib
from datetime import datetime, timezone
from pathlib import Path

import requests
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from lxml import etree

import events
import norm

ROOT = Path(__file__).resolve().parent
STATE = Path(os.environ.get("GUIDE_STATE", "guide-state")).resolve()
SRC_DIR = STATE / "src"
OUT = Path("guide-out").resolve()
FEED_BRANCH = "guide-feed"
PAST_H = 12          # programmes kept from this many hours ago
AHEAD_D = 4          # ...up to this many days ahead (Zapp shows 3 by default; the box saves all of it)
DESC_MAX = 400       # same cut as the app
PAID_MIN_GAP_H = 5   # the paid links are downloaded at most every 5 hours...
PAID_MAX_PER_DAY = 6  # ...and never more than 6 times a day each (the limit is 20)
COUNTRY_MIN = 15     # free country guides are added for countries with at least this many channels
MAX_FREE = 100       # at most this many free guide files (each takes 1–2 s)
UA = {"User-Agent": "Mozilla/5.0 (ZappCloudGuide/1.0)"}

T0 = time.time()
SECRETS = []


def log(msg):
    for s in SECRETS:
        if s:
            msg = msg.replace(s, "***")
    print(f"[{time.time() - T0:6.1f}s] {msg}", flush=True)


def mask(*vals):
    for v in vals:
        if v and len(v) >= 3:
            SECRETS.append(v)
            print(f"::add-mask::{v}", flush=True)


def safe_err(e):
    m = f"{type(e).__name__}: {e}"
    for s in SECRETS:
        if s:
            m = m.replace(s, "***")
    return re.sub(r"https?://\S+", "<link>", m)[:300]


# ------------------------------------------------------------------ key + encryption
CROCK = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def norm_key(code):
    c = re.sub(r"[^A-Za-z0-9]", "", code).upper().replace("O", "0").replace("I", "1").replace("L", "1")
    return c


def key_material(code):
    c = norm_key(code).encode()
    aes = hashlib.sha256(b"zapp-guide-key-v1|" + c).digest()
    feed = hashlib.sha256(b"zapp-guide-feed-v1|" + c).hexdigest()[:16]
    return aes, feed


CHUNK = 1 << 20


def encrypt_file(src, dst, aes_key, feed_id, name):
    """Chunked AES-256-GCM: 'ZGE1' + per chunk [u32 len][12 nonce][ciphertext+tag]; the chunk's place, the file name
    and whether it is the last one are authenticated, so a cut, swapped or re-ordered file never decrypts."""
    aead = AESGCM(aes_key)
    data = Path(src).read_bytes()
    parts = [data[i:i + CHUNK] for i in range(0, len(data), CHUNK)] or [b""]
    with open(dst, "wb") as o:
        o.write(b"ZGE1")
        for i, p in enumerate(parts):
            last = 1 if i == len(parts) - 1 else 0
            nonce = os.urandom(12)
            ct = aead.encrypt(nonce, p, f"{feed_id}|{name}|{i}|{last}".encode())
            o.write(len(ct).to_bytes(4, "big"))
            o.write(nonce)
            o.write(ct)


def decrypt_file(src, aes_key, feed_id, name):
    aead = AESGCM(aes_key)
    b = Path(src).read_bytes()
    assert b[:4] == b"ZGE1"
    pos, i, out, done = 4, 0, bytearray(), False
    while pos < len(b):
        n = int.from_bytes(b[pos:pos + 4], "big")
        nonce = b[pos + 4:pos + 16]
        ct = b[pos + 16:pos + 16 + n]
        pos += 16 + n
        for last in (0, 1):
            try:
                out += aead.decrypt(nonce, ct, f"{feed_id}|{name}|{i}|{last}".encode())
                done = last == 1
                break
            except Exception:
                if last == 1:
                    raise
        i += 1
    assert done, "file cut short"
    return bytes(out)


# ------------------------------------------------------------------ playlist
def load_playlist(url):
    from urllib.parse import urlparse, parse_qs
    u = urlparse(url.strip())
    q = parse_qs(u.query)
    user = (q.get("username") or [""])[0]
    pw = (q.get("password") or [""])[0]
    base = f"{u.scheme}://{u.netloc}"
    mask(user, pw, u.netloc, u.hostname or "")
    if user and pw:
        api = f"{base}/player_api.php"
        cats = {}
        for c in http_json(api, {"username": user, "password": pw, "action": "get_live_categories"}) or []:
            cats[str(c.get("category_id"))] = c.get("category_name") or ""
        rows = http_json(api, {"username": user, "password": pw, "action": "get_live_streams"}) or []
        chans = []
        for r in rows:
            sid = str(r.get("stream_id") or "").strip()
            if not sid:
                continue
            chans.append({"sid": sid, "name": (r.get("name") or "").strip(), "cat": cats.get(str(r.get("category_id")), ""),
                          "tvg": (r.get("epg_channel_id") or "").strip(), "arch": str(r.get("tv_archive") or "0") not in ("0", "")})
        return chans, (u.hostname or "").lower()
    # plain M3U link
    text = http_get(url, timeout=120).text
    chans, attrs, name = [], {}, ""
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("#EXTINF"):
            attrs = dict(re.findall(r'([\w-]+)="([^"]*)"', line))
            name = line.rsplit(",", 1)[-1].strip()
        elif line and not line.startswith("#") and name:
            m = re.search(r"/(\d+)(?:\.\w{1,5})?$", line.split("?")[0])
            sid = m.group(1) if m else hashlib.md5(line.encode()).hexdigest()
            chans.append({"sid": sid, "name": attrs.get("tvg-name") or name, "cat": attrs.get("group-title", ""), "tvg": attrs.get("tvg-id", "").strip()})
            name = ""
    return chans, (u.hostname or "").lower()


def http_get(url, params=None, timeout=60, **kw):
    last = None
    for attempt in range(4):
        try:
            r = requests.get(url, params=params, timeout=timeout, headers=UA, **kw)
            if r.status_code >= 500 or r.status_code == 429:
                raise IOError(f"HTTP {r.status_code}")
            r.raise_for_status()
            return r
        except Exception as e:  # noqa
            last = e
            time.sleep(3 * (attempt + 1))
    raise last


def http_json(url, params):
    return http_get(url, params=params, timeout=180).json()


# ------------------------------------------------------------------ sources
ES = "https://epgshare01.online/epgshare01/epg_ripper_{}.xml.gz"
ES_FILES = {
    "GB": ["UK1"], "IE": ["IE1"], "IT": ["IT1"], "ES": ["ES1"], "DE": ["DE1"], "FR": ["FR1"], "PT": ["PT1"], "NL": ["NL1"],
    "BE": ["BE2"], "CH": ["CH1"], "AT": ["AT1"], "US": ["US2"], "CA": ["CA2"], "AU": ["AU1"], "TR": ["TR1"], "GR": ["GR1"],
    "AL": ["AL1"], "PL": ["PL1"], "RO": ["RO1"], "HU": ["HU1"], "CZ": ["CZ1"], "SE": ["SE1"], "NO": ["NO1"], "DK": ["DK1"],
    "FI": ["FI1"], "BR": ["BR1"], "MX": ["MX1"], "IN": ["IN1"], "ZA": ["ZA1"], "ARB": ["BEIN1", "AE1"], "AE": ["AE1"],
}


class Source:
    def __init__(self, sid, label, url, country="", paid=False):
        self.sid, self.label, self.url, self.country, self.paid = sid, label, url, country, paid
        self.file = None
        self.ok = False
        self.error = ""
        self.channels = {}     # guide id -> (names, country)
        self.progs = {}        # guide id -> list[(start, stop, title, desc)]
        self.fresh = False
        self.size = 0


def detect_countries(chans):
    cnt = {}
    for c in chans:
        cc = norm.split_country(c["name"], c["cat"])[0]
        if cc:
            cnt[cc] = cnt.get(cc, 0) + 1
    return sorted([k for k, v in cnt.items() if v >= COUNTRY_MIN], key=lambda k: -cnt[k]), cnt


EXTRA = {  # third free sources (daily, 7 days ahead), added for the countries the playlist has
    "GB": [("talk:UK", "EPGTalk UK", "https://raw.githubusercontent.com/acidjesuz/EPGTalk/master/UK_guide.xml.gz"),
           ("fv:UK", "Freeview UK", "https://raw.githubusercontent.com/dp247/Freeview-EPG/master/epg.xml")],
    "US": [("talk:US", "EPGTalk US", "https://raw.githubusercontent.com/acidjesuz/EPGTalk/master/US_guide.xml.gz")],
    "MX": [("talk:LAT", "EPGTalk Latino", "https://raw.githubusercontent.com/acidjesuz/EPGTalk/master/Latino_guide.xml.gz")],
    "LAT": [("talk:LAT", "EPGTalk Latino", "https://raw.githubusercontent.com/acidjesuz/EPGTalk/master/Latino_guide.xml.gz")],
}


ES_PREFIX = {"GB": "UK", "ARB": "AE"}   # ISO code -> epgshare01 file prefix when they differ


def epgshare_files(countries):
    """file names on epgshare01 for these countries, read from its live file list (falls back to the known names)"""
    names = []
    try:
        html = requests.get("https://epgshare01.online/epgshare01/", headers=UA, timeout=30).text
        names = sorted(set(re.findall(r"epg_ripper_([A-Z0-9_]+)\.xml\.gz", html)))
    except Exception as e:
        log(f"epgshare01 list failed: {safe_err(e)}")
    out = []
    for cc in countries:
        if names:
            pre = ES_PREFIX.get(cc, cc)
            hit = [n for n in names if re.fullmatch(pre + r"\d+", n)]
            out += [(cc, n) for n in hit[:3]]
        else:
            out += [(cc, n) for n in ES_FILES.get(cc, [])]
    if names:
        log(f"epgshare01 has {len(names)} files: {' '.join(names)}")
    # worldwide sport guides (beIN, DAZN, ...) and the free streaming services (Pluto, Samsung, Roku, Tubi, Plex …)
    # that many playlists carry as whole folders
    extra = [n for n in names if re.search(r"(BEIN|DAZN|SPORT|ESPN|PLUTO|SAMSUNG|ROKU|TUBI|PLEX|DISTRO|STIRR|XUMO|RAKUTEN|FREEVEE|VIZIO|LGCHANNELS|US_LOCAL|PEACOCK|AMCCHANNELS|ALJAZEERA|ASIANTELEVISION|FAST)", n)] if names else ["BEIN1"]
    out += [("", n) for n in extra[:24]]
    return out


def build_sources(countries):
    srcs = []
    w, e = os.environ.get("EPG_WORLD", "").strip(), os.environ.get("EPG_EU", "").strip()
    for v in (w, e):
        mask(v, v.rstrip("/").rsplit("/", 1)[-1])
    if w:
        srcs.append(Source("paidW", "Paid guide (World)", w, paid=True))
    if e:
        srcs.append(Source("paidE", "Paid guide (EU)", e, paid=True))
    free = []
    es = epgshare_files(countries)
    # each country's free guides together (epgshare01 + the third sources), countries with most channels first
    for cc in countries:
        for c2, f in es:
            if c2 == cc:
                free.append(Source(f"es:{f}", f"epgshare01 {f}", ES.format(f), cc if len(cc) == 2 else ""))
        for sid, label, url in EXTRA.get(cc, []):
            free.append(Source(sid, label, url, cc if len(cc) == 2 else ""))
    for c2, f in es:   # worldwide sport guides
        if not c2:
            free.append(Source(f"es:{f}", f"epgshare01 {f}", ES.format(f)))
    seen = set()
    for s in free:
        if s.url in seen:
            continue
        seen.add(s.url)
        srcs.append(s)
        if len(srcs) >= MAX_FREE + 2:
            break
    return srcs


def download(src, dl, force_paid):
    """conditional download into the state folder; the paid links are rationed (see PAID_*)"""
    SRC_DIR.mkdir(parents=True, exist_ok=True)
    fn = SRC_DIR / (hashlib.sha1(src.sid.encode()).hexdigest()[:16] + ".gz")
    meta = dl.setdefault(src.sid, {})
    now = time.time()
    today = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    if meta.get("day") != today:
        meta["day"], meta["count"] = today, 0
    if src.paid and fn.exists():
        too_soon = now - meta.get("at", 0) < PAID_MIN_GAP_H * 3600
        if (too_soon and not force_paid) or meta.get("count", 0) >= PAID_MAX_PER_DAY:
            src.file, src.ok, src.size = fn, True, fn.stat().st_size
            src.fresh = meta.get("changed_at", 0) > meta.get("used_at", 0)
            return
    hdr = dict(UA)
    if fn.exists() and not src.paid:
        if meta.get("etag"):
            hdr["If-None-Match"] = meta["etag"]
        if meta.get("lm"):
            hdr["If-Modified-Since"] = meta["lm"]
    tmp = fn.with_suffix(".part")
    try:
        with requests.get(src.url, headers=hdr, timeout=(30, 600), stream=True) as r:
            if r.status_code == 304:
                src.file, src.ok, src.size = fn, True, fn.stat().st_size
                return
            r.raise_for_status()
            h = hashlib.sha256()
            with open(tmp, "wb") as o:
                for chunk in r.iter_content(1 << 20):
                    o.write(chunk)
                    h.update(chunk)
            if src.paid:
                meta["count"] = meta.get("count", 0) + 1
                meta["at"] = now
            meta["etag"], meta["lm"] = r.headers.get("ETag", ""), r.headers.get("Last-Modified", "")
        if tmp.stat().st_size < 200:
            raise IOError("empty file")
        digest = h.hexdigest()
        if digest != meta.get("sha"):
            meta["sha"], meta["changed_at"] = digest, now
        tmp.replace(fn)
        src.file, src.ok, src.size = fn, True, fn.stat().st_size
    except Exception as e:
        tmp.unlink(missing_ok=True)
        src.error = safe_err(e)
        if fn.exists():  # yesterday's copy keeps the guide going
            src.file, src.ok, src.size = fn, True, fn.stat().st_size
            src.error += " (used the last good copy)"


def open_xml(path):
    f = open(path, "rb")
    head = f.read(2)
    f.seek(0)
    return gzip.GzipFile(fileobj=f) if head == b"\x1f\x8b" else f


def read_channels(src):
    """the <channel> list only (guides list channels first, so reading stops at the first programme)"""
    ctx = etree.iterparse(open_xml(src.file), events=("end",), tag=("channel", "programme"), recover=True, huge_tree=True)
    for _, el in ctx:
        if el.tag == "programme":
            break
        cid = el.get("id") or ""
        if cid:
            names = [(d.text or "").strip() for d in el.findall("display-name") if (d.text or "").strip()]
            src.channels[cid] = names or [cid]
        el.clear()
        while el.getprevious() is not None:
            del el.getparent()[0]


_TS = re.compile(r"(\d{4})(\d\d)(\d\d)(\d\d)(\d\d)(\d\d)?\s*([+-]\d{4})?")


def parse_ts(s):
    m = _TS.match(s or "")
    if not m:
        return None
    y, mo, d, h, mi = (int(m.group(i)) for i in range(1, 6))
    sec = int(m.group(6) or 0)
    try:
        t = int(datetime(y, mo, d, h, mi, sec, tzinfo=timezone.utc).timestamp())
    except ValueError:
        return None
    off = m.group(7)
    if off:
        sign = 1 if off[0] == "+" else -1
        t -= sign * (int(off[1:3]) * 3600 + int(off[3:5]) * 60)
    return t


def clean_text(s, cut=None):
    s = (s or "").replace("\t", " ").replace("\r", " ").replace("\n", " ").strip()
    return s[:cut] if cut else s


def read_programmes(src, needed, win_from, win_to):
    if not needed:
        return
    ctx = etree.iterparse(open_xml(src.file), events=("end",), tag="programme", recover=True, huge_tree=True)
    for _, el in ctx:
        ch = el.get("channel")
        if ch in needed:
            a, b = parse_ts(el.get("start")), parse_ts(el.get("stop"))
            if a is not None and b is not None and b > win_from and a < win_to and b > a:
                t = el.find("title")
                d = el.find("desc")
                title = clean_text(t.text if t is not None else "")
                if title:
                    src.progs.setdefault(ch, []).append((a, b, title, clean_text(d.text if d is not None else "", DESC_MAX)))
        el.clear()
        while el.getprevious() is not None:
            del el.getparent()[0]


# ------------------------------------------------------------------ matching (same order as Zapp: id -> exact name -> fuzzy)
_CALL = re.compile(r"\b([KW][A-Z]{2,3})(?:[-. ]?(?:DT|TV|LD|CD|HD)?\d?)?\b")


def callsign(text):
    """US local station call sign ("WCIV", "KOMO") written in a name or guide id"""
    m = re.search(r"\(([KW][A-Z]{2,3})[-. ]?\w{0,3}\)", text.upper())
    return m.group(1) if m else None


def _raw(name):
    """letters and digits only, nothing else changed: "Sky Sports News" -> "skysportsnews" (keeps sport/sports apart)"""
    return re.sub(r"[^0-9a-z]", "", (name or "").lower())


def exact_first(lst, name):
    """Candidates from different guides that are the same name to the matcher ("Sky Sport News" DE and "Sky Sports
    News" UK): the one whose own name is written inside the playlist name goes first. Different names keep their order."""
    raw = _raw(name)
    def fits(c):
        return any(r and r in raw for r in (_raw(n) for n in c[0].channels.get(c[1], [])))
    def key(c):
        names = c[0].channels.get(c[1], [])
        return norm.parse(names[0])[1] if names else ""
    def rawlen(c):
        names = c[0].channels.get(c[1], [])
        return len(_raw(names[0])) if names else 0
    k0 = key(lst[0])
    if fits(lst[0]):
        return lst
    for i in range(1, len(lst)):
        # only a real difference in the name itself (sport / sports), not a plain "HD" more or less
        if fits(lst[i]) and key(lst[i]) == k0 and rawlen(lst[i]) >= rawlen(lst[0]):
            return [lst[i]] + lst[:i] + lst[i + 1:]
    return lst


class Index:
    def __init__(self, src):
        self.src = src
        self.by_raw, self.exact, self.any_key, self.tok, self.calls = {}, {}, {}, {}, {}
        self.same = {}     # name key -> every guide channel with that key (the first one is not always the right one)
        self.entries = []
        for cid, names in src.channels.items():
            self.by_raw.setdefault(cid.lower(), cid)
            c0, key0, toks = norm.parse(names[0])
            idc = norm.split_country(cid)[0]
            country = c0 or idc or src.country
            keys = [key0] + [norm.parse(n)[1] for n in names[1:]]
            for k, n in zip(keys, names):
                if k:
                    self.exact.setdefault(country + "|" + k, cid)
                    self.any_key.setdefault(k, cid)
                    self.same.setdefault(k, []).append((cid, _raw(n)))
            for txt in [cid] + names:
                for m in _CALL.finditer(txt.upper()):
                    self.calls.setdefault(m.group(1), cid)
            ts = set(toks)
            if ts:
                i = len(self.entries)
                self.entries.append((cid, country, ts, {t for t in ts if t.isdigit()}))
                for t in ts:
                    self.tok.setdefault(t, []).append(i)

    def prefer(self, key, hit, name):
        """Several guide channels share a name key ("Sky Sport News" in Germany, "Sky Sports News" in the UK): the one
        whose name is written exactly inside the playlist name wins, the longest such name first."""
        if not PREFER_EXACT or not hit:
            return hit
        lst = self.same.get(key)
        if not lst or len(lst) < 2:
            return hit
        raw = _raw(name)
        best, best_len = None, 0
        for cid, r in lst:
            if r and r in raw and len(r) > best_len:
                best, best_len = cid, len(r)
        return best or hit

    def resolve(self, ch, parsed):
        if ch["tvg"]:
            hit = self.by_raw.get(ch["tvg"].lower())
            if hit:
                return hit, "id"
        country, key, toks = parsed
        if not key:
            return None, None
        if country:
            hit = self.exact.get(country + "|" + key)
            if hit:
                return self.prefer(key, hit, ch["name"]), "name"
        hit = self.exact.get("|" + key)
        if hit:
            return self.prefer(key, hit, ch["name"]), "name"
        if not country:
            hit = self.any_key.get(key)
            if hit:
                return self.prefer(key, hit, ch["name"]), "name"
        cs = callsign(ch["name"])
        if cs and country in ("", "US", "CA") and cs in self.calls:
            return self.calls[cs], "name"
        return self.fuzzy(parsed), "fuzzy"

    def fuzzy(self, parsed):
        country, _, toks = parsed
        ts = set(toks)
        if not ts:
            return None
        nums = {t for t in ts if t.isdigit()}
        hits = {}
        for t in ts:
            lst = self.tok.get(t)
            if not lst or len(lst) > 400:
                continue
            for i in lst:
                hits[i] = hits.get(i, 0) + 1
        best, best_score = None, 0.0
        for i, inter in hits.items():
            cid, ec, ets, enums = self.entries[i]
            if enums != nums:
                continue
            if country and ec and ec != country:
                continue
            score = 2.0 * inter / (len(ts) + len(ets))
            if country and ec == country:
                score += 0.05
            if score > best_score:
                best, best_score = cid, score
        return best if best_score >= 0.8 else None


FILL_STEP = 6 * 3600
# from this build on, stand-in schedules are left out completely: such a channel gets no guide (Zapp shows nothing for it)
# instead of its own name as a "programme" every 6 hours. Starts with the morning build of 12 Dec (announced to the owner).
STANDINS_DROP_FROM = datetime(2026, 12, 12, 5, 0, tzinfo=timezone.utc)
# from this build on, guide channels sharing a name key are told apart by the exact name (Sky Sports News UK vs
# Sky Sport News DE); dated so the change arrives with the morning build, not the moment it is saved
PREFER_EXACT_FROM = datetime(2026, 12, 15, 11, 0, tzinfo=timezone.utc)
PREFER_EXACT = datetime.now(timezone.utc) >= PREFER_EXACT_FROM or os.environ.get("PREFER_EXACT") == "1"


def is_filler(lst):
    """a stand-in schedule, not a real one: the same title all day in long blocks (e.g. the channel's own name every
    6 hours). Providers make these blocks from the moment they write the file, so they move every time."""
    return bool(lst) and len({p[2] for p in lst}) == 1 and all(p[1] - p[0] >= 2 * 3600 for p in lst)


def steady_filler(lst, now_ts, win_from):
    """the same stand-in on fixed 6-hour blocks (00, 06, 12, 18 UTC) up to 2 days ahead: identical in every build,
    so it never fills the changes files with the same blocks moved by an hour or two"""
    title, desc = lst[0][2], lst[0][3]
    a = (win_from // FILL_STEP) * FILL_STEP
    end = (now_ts // FILL_STEP) * FILL_STEP + 2 * 86400
    out = []
    while a < end:
        out.append((a, a + FILL_STEP, title, desc))
        a += FILL_STEP
    return out


SEPARATOR = re.compile(r"^\s*([#=*~\-–—_|•●◆★]{2,}).*\1?\s*$|^\s*[#=*~\-–—_|•●◆★]{2,}|[#=*~\-–—_|•●◆★]{2,}\s*$")


def is_separator(name):
    """folder title rows that providers put between channels, e.g. "## NOW TV SPORT HD/RAW ##" or "===== UK ====" """
    return bool(SEPARATOR.search(name or ""))


def stable_key(src, cid):
    h = hashlib.sha1((src.sid + "|" + cid).encode()).digest()
    return base64.b32encode(h).decode().rstrip("=").lower()[:12]


# ------------------------------------------------------------------ main
def main():
    force = os.environ.get("FORCE", "").lower() in ("1", "true", "yes")
    test = not os.environ.get("PLAYLIST_URL")
    code = os.environ.get("GUIDE_KEY", "").strip()
    if test:
        log("No PLAYLIST_URL secret yet: running a TEST build with a public sample playlist (UK)")
        playlist_url = "https://iptv-org.github.io/iptv/countries/uk.m3u"
        code = "ZAPP-TEST0-TEST0-TEST0-TEST0"
    else:
        playlist_url = os.environ["PLAYLIST_URL"]
        mask(playlist_url)
        if not code:
            log("GUIDE_KEY secret is missing – stopping")
            sys.exit(1)
    mask(code, norm_key(code))
    aes, feed_id = key_material(code)
    STATE.mkdir(parents=True, exist_ok=True)
    OUT.mkdir(parents=True, exist_ok=True)
    # timed runs come in pairs about 2 hours apart (GitHub sometimes drops a timed run); a timed run that starts
    # less than ~2 hours after a published guide (a late first run, say) is not needed
    if os.environ.get("GITHUB_EVENT_NAME") == "schedule" and not force and (STATE / "last.json").exists():
        try:
            made = json.loads((STATE / "last.json").read_text()).get("created", 0)
            if made and time.time() - made < 110 * 60:
                log(f"a guide was published {int((time.time() - made) / 60)} min ago – this timed run is not needed")
                summary("Skipped: a guide was published less than 2 hours ago.")
                return
        except Exception:
            pass
    dl_file = STATE / "downloads.json"
    dl = json.loads(dl_file.read_text()) if dl_file.exists() else {}
    report = {"started": int(T0), "test": test, "errors": []}

    # 1. playlist
    chans, host = load_playlist(playlist_url)
    log(f"playlist: {len(chans):,} live channels")
    if len(chans) < 10:
        raise SystemExit("the playlist returned almost no channels – nothing published")
    pl_sig = hashlib.sha1(json.dumps([(c["sid"], c["name"], c["tvg"], c["cat"]) for c in chans]).encode()).hexdigest()
    countries, ccount = detect_countries(chans)
    if test and not countries:
        countries = ["GB"]
    log(f"countries with {COUNTRY_MIN}+ channels: {', '.join(countries[:30])}")

    # 2. sources
    srcs = build_sources(countries)
    for s in srcs:
        t = time.time()
        download(s, dl, force)
        log(f"{s.label}: {'ok' if s.ok else 'FAILED'} {s.size / 1e6:.1f} MB {time.time() - t:.0f}s {s.error}")
    dl_file.write_text(json.dumps(dl))
    srcs = [s for s in srcs if s.ok]
    if not any(s.paid for s in srcs) and not test:
        report["errors"].append("paid guides not available – built from the free guides only")

    # nothing changed since the last published version: done in a minute
    sig_now = hashlib.sha1((pl_sig + "|" + "|".join(f"{s.sid}={dl.get(s.sid, {}).get('sha', '')}" for s in srcs)
                            + f"|v3|{datetime.now(timezone.utc):%Y%m%d}").encode()).hexdigest()
    last = json.loads((STATE / "last.json").read_text()) if (STATE / "last.json").exists() else {}
    if not force and last.get("sig") == sig_now and last.get("feed") == feed_id:
        log("playlist and every guide are the same as for the published version – nothing to do")
        summary(f"Nothing changed since version {last.get('version')} – no new files.")
        return

    # 3. channels of every guide
    for s in srcs:
        try:
            read_channels(s)
        except Exception as e:
            s.error = safe_err(e)
        log(f"{s.label}: {len(s.channels):,} guide channels")
    srcs = [s for s in srcs if s.channels]
    idx = [Index(s) for s in srcs]

    # 4. links: up to 3 candidates per channel, in source priority order
    now = datetime.now(timezone.utc)
    win_from = int(now.timestamp()) - PAST_H * 3600
    win_to = int(now.timestamp()) + AHEAD_D * 86400
    cands = {}
    needed = {s.sid: set() for s in srcs}
    for ch in chans:
        lst = []
        if is_separator(ch["name"]):
            cands[ch["sid"]] = lst          # a folder title row ("## NOW TV SPORT ##"), not a channel: never a guide
            continue
        parsed = norm.parse(ch["name"], ch["cat"])
        for ix in idx:
            cid, how = ix.resolve(ch, parsed)
            if cid:
                lst.append((ix.src, cid, how))
                needed[ix.src.sid].add(cid)
                if len(lst) >= 3:
                    break
        if PREFER_EXACT and len(lst) > 1:
            lst = exact_first(lst, ch["name"])
        cands[ch["sid"]] = lst
    log(f"linked: {sum(1 for v in cands.values() if v):,} channels have a guide candidate")

    # 5. programmes, only for linked guide channels
    for s in srcs:
        t = time.time()
        try:
            read_programmes(s, needed[s.sid], win_from, win_to)
        except Exception as e:
            s.error = safe_err(e)
        log(f"{s.label}: {sum(len(v) for v in s.progs.values()):,} programmes for {len(s.progs):,} channels ({time.time() - t:.0f}s)")

    # 6. pick per channel: the first candidate that really has programmes; else an event entry from the name
    mapping, progs, names = {}, {}, {}
    how_count = {"id": 0, "name": 0, "fuzzy": 0, "event": 0}
    src_count = {}
    per_folder = {}
    drop_standins = now >= STANDINS_DROP_FROM or os.environ.get("DROP_STANDINS") == "1"
    standins = 0
    for ch in chans:
        # a real schedule wins over a stand-in one, even from a later source; a stand-in only when nothing better exists
        have = [(s, cid, how) for s, cid, how in cands[ch["sid"]] if s.progs.get(cid)]
        pick = next((c for c in have if not is_filler(c[0].progs[c[1]])), None)
        if pick is None and have:
            if drop_standins:
                standins += 1        # only a stand-in: no guide (an event channel still gets its entry from the name below)
            else:
                pick = have[0]
        key = None
        if pick:
            s, cid, how = pick
            key = stable_key(s, cid)
            if key not in progs:
                lst = sorted({p[0]: p for p in s.progs[cid]}.values())
                if is_filler(lst):
                    lst = steady_filler(lst, int(now.timestamp()), win_from)
                progs[key] = lst
                names[key] = s.channels[cid][0]
            how_count[how] += 1
            src_count[s.label] = src_count.get(s.label, 0) + 1
        else:
            ev = events.parse(ch["name"], ch["cat"], now, win_from, win_to)
            if ev:
                key = "e" + hashlib.sha1(ch["sid"].encode()).hexdigest()[:11]
                progs[key] = ev
                names[key] = ch["name"]
                how_count["event"] += 1
                src_count["Event channels (from name)"] = src_count.get("Event channels (from name)", 0) + 1
        f = per_folder.setdefault(ch["cat"] or "(no folder)", [0, 0, []])
        f[0] += 1
        if key:
            mapping[ch["sid"]] = (key, ch["name"])
            f[1] += 1
        else:
            f[2].append(ch["name"])
    covered = len(mapping)
    log(f"guide for {covered:,} of {len(chans):,} channels ({100.0 * covered / len(chans):.1f}%) – "
        f"by id {how_count['id']:,}, name {how_count['name']:,}, fuzzy {how_count['fuzzy']:,}, events {how_count['event']:,}")
    total_progs = sum(len(v) for v in progs.values())
    if drop_standins:
        log(f"stand-in schedules left out: {standins:,} channels (they only had their own name every few hours)")
    # a sudden collapse (a guide or the playlist failing) is never published: everyone keeps the last good guide
    # (the build that first leaves the stand-ins out compares with the last count minus those channels)
    base_cov = last.get("covered") or 0
    if base_cov and drop_standins and not last.get("no_standins"):
        base_cov = max(0, base_cov - standins)
    if base_cov and covered < 0.6 * base_cov and last.get("feed") == feed_id:
        msg = f"only {covered:,} channels have a guide now (last version: {base_cov:,}) – not published, the last good guide stays"
        log(msg)
        summary("Not published: " + msg)
        raise SystemExit(1)

    # 7. files: full + changes since the last version
    version = now.strftime("%Y%m%d%H%M")
    header = f"{win_from}\t{win_to}"
    full_plain = OUT / "full.txt.gz"
    write_payload(full_plain, f"ZAPPGUIDE\t1\t{version}\t{int(time.time())}\t{header}", mapping, names, progs, None)
    # changes files from each of the last versions a box may still have (a box that skipped a few versions still
    # gets only the changes, never the whole guide again)
    hist_file = STATE / "hist.pkl"
    hist = []
    if hist_file.exists():
        try:
            hist = [h for h in pickle.loads(hist_file.read_bytes()) if h.get("feed") == feed_id]
        except Exception:
            hist = []
    prev_file = STATE / "prev.pkl"   # older state format: the last version's programmes
    if not hist and prev_file.exists():
        try:
            prev = pickle.loads(prev_file.read_bytes())
            if prev.get("feed") == feed_id:
                hist = [fingerprint(prev["version"], feed_id, prev["progs"])]
        except Exception:
            pass
    cur = fingerprint(version, feed_id, progs)
    cur_starts = {k: {p[0] for p in lst} for k, lst in progs.items()}
    files = {"full": None}
    deltas = []
    for name_kind, plain in (("full", full_plain),):
        nm = f"full-{version}.zge"
        encrypt_file(plain, OUT / nm, aes, feed_id, nm)
        assert decrypt_file(OUT / nm, aes, feed_id, nm) == plain.read_bytes()   # self-check: it really opens with the key
        files["full"] = {"f": nm, "sha256": hashlib.sha256((OUT / nm).read_bytes()).hexdigest(), "size": (OUT / nm).stat().st_size}
        log(f"full: {files['full']['size'] / 1e6:.1f} MB")
    # the same guide as a finished database: the box only downloads it and switches over, nothing is saved row by row.
    # An extra for apps that know it; if it cannot be made, everything else is published as always
    files["file"] = None
    arch_keys = {mapping[c["sid"]][0] for c in chans if c.get("arch") and c["sid"] in mapping}
    past = keep_past(progs, arch_keys, feed_id, int(now.timestamp()))
    try:
        gdb = OUT / "guide.db"
        plain_size = write_guide_file(gdb, version, mapping, names, progs, past)
        gz = OUT / "guide.db.gz"
        with open(gdb, "rb") as i, gzip.open(gz, "wb", compresslevel=6) as o:
            shutil.copyfileobj(i, o, 1 << 20)
        gdb.unlink()
        nm = f"guide-{version}.zgd"
        encrypt_file(gz, OUT / nm, aes, feed_id, nm)
        assert decrypt_file(OUT / nm, aes, feed_id, nm) == gz.read_bytes()
        size = (OUT / nm).stat().st_size
        if size < 95_000_000:      # GitHub takes files up to 100 MB
            files["file"] = {"f": nm, "sha256": hashlib.sha256((OUT / nm).read_bytes()).hexdigest(), "size": size, "plain": plain_size, "fmt": GUIDE_FMT}
        log(f"finished guide file: {size / 1e6:.1f} MB ({plain_size / 1e6:.0f} MB on the box), history for {len(past):,} catch-up channels")
    except Exception as e:
        report["errors"].append("guide file: " + safe_err(e))
        log("guide file not made: " + safe_err(e))
    for h in reversed(hist[-HISTORY:]):          # newest first
        base = h["version"]
        plain = OUT / f"delta-{base}.txt.gz"
        write_delta(plain, f"ZAPPDELTA\t1\t{version}\t{base}\t{int(time.time())}\t{header}", mapping, names, progs, cur, cur_starts, h, win_from, int(now.timestamp()))
        if plain.stat().st_size > full_plain.stat().st_size * 1.05:
            continue   # bigger than the full file: that box takes the full one (changes are quicker to save, so up to that size they win)
        nm = f"delta-{version}-from-{base}.zge"
        encrypt_file(plain, OUT / nm, aes, feed_id, nm)
        assert decrypt_file(OUT / nm, aes, feed_id, nm) == plain.read_bytes()
        deltas.append({"f": nm, "sha256": hashlib.sha256((OUT / nm).read_bytes()).hexdigest(), "size": (OUT / nm).stat().st_size, "base": base})
    if deltas:
        files["delta"] = deltas[0]   # the newest one, for apps that only know one changes file
        log("changes files: " + ", ".join(f"from {d['base']} {d['size'] / 1e6:.1f} MB" for d in deltas))

    report.update({
        "version": version, "created": int(time.time()), "playlist_channels": len(chans), "covered": covered,
        "by_how": how_count, "by_source": src_count, "programmes": total_progs, "guide_channels": len(progs),
        "countries": {c: ccount[c] for c in countries},
        "sources": [{"label": s.label, "channels": len(s.channels), "programmes": sum(len(v) for v in s.progs.values()), "error": s.error, "mb": round(s.size / 1e6, 1)} for s in srcs],
        "folders": sorted([{"folder": k, "total": v[0], "covered": v[1], "missing": v[2][:200]} for k, v in per_folder.items()], key=lambda x: x["covered"] - x["total"]),
        "paid_downloads_today": {k: v.get("count", 0) for k, v in dl.items() if k.startswith("paid")},
        "seconds": int(time.time() - T0),
    })
    rep_plain = OUT / "report.json.gz"
    with gzip.open(rep_plain, "wt", encoding="utf-8") as o:
        json.dump(report, o)
    encrypt_file(rep_plain, OUT / "report.zge", aes, feed_id, "report.zge")

    manifest = {"v": 1, "version": version, "created": int(time.time()), "host": hashlib.sha256(host.encode()).hexdigest()[:16],
                "full": files["full"], "file": files["file"], "delta": files.get("delta"), "deltas": deltas, "coverage": round(100.0 * covered / len(chans), 1),
                "channels": len(chans), "covered": covered}
    publish(feed_id, manifest, [OUT / files["full"]["f"]] + ([OUT / files["file"]["f"]] if files["file"] else []) + [OUT / d["f"] for d in deltas] + [OUT / "report.zge"])

    # 8. remember for next time (only after a successful publish)
    hist_file.write_bytes(pickle.dumps((hist + [cur])[-HISTORY:], protocol=5))
    (STATE / "past.pkl").write_bytes(pickle.dumps({"feed": feed_id, "past": past, "last": {k: progs[k] for k in arch_keys if k in progs}}, protocol=5))
    prev_file.unlink(missing_ok=True)
    (STATE / "last.json").write_text(json.dumps({"sig": sig_now, "version": version, "feed": feed_id, "covered": covered, "created": int(time.time()), "no_standins": drop_standins}))
    summary(f"Version **{version}** published · guide for **{covered:,} of {len(chans):,}** channels "
            f"({manifest['coverage']}%) · {total_progs:,} programmes · full {files['full']['size'] / 1e6:.1f} MB"
            + (f" · changes {files['delta']['size'] / 1e6:.1f} MB" if files.get("delta") else "") + f" · {int(time.time() - T0)} s")
    log("done")


GUIDE_FMT = 1
PAST_KEEP_H = 72     # history of catch-up channels (Zapp shows 3 days back)


def keep_past(progs, arch_keys, feed_id, now_ts):
    """programmes of catch-up channels that have left the normal 12-hour window, collected from build to build"""
    old = {}
    f = STATE / "past.pkl"
    if f.exists():
        try:
            old = pickle.loads(f.read_bytes())
            if old.get("feed") != feed_id:
                old = {}
        except Exception:
            old = {}
    out = {}
    for k in arch_keys:
        cur = progs.get(k) or []
        first = min((p[0] for p in cur), default=now_ts)
        seen = {}
        for p in (old.get("past") or {}).get(k, []) + (old.get("last") or {}).get(k, []):
            if now_ts - PAST_KEEP_H * 3600 < p[1] and p[1] <= first and p[0] < p[1]:
                seen[p[0]] = p
        if seen:
            out[k] = [seen[a] for a in sorted(seen)]
    return out


def write_guide_file(path, version, mapping, names, progs, past=None):
    """the guide as a ready-to-read SQLite file. Texts that repeat are stored once; rows lie in the order they are read
    (channel, time). Only features every Android version since 5.0 has."""
    Path(path).unlink(missing_ok=True)
    d = sqlite3.connect(path)
    d.executescript("""PRAGMA page_size=4096; PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF; PRAGMA encoding='UTF-8';
        CREATE TABLE info(k TEXT NOT NULL PRIMARY KEY, v TEXT NOT NULL);
        CREATE TABLE ch(id INTEGER PRIMARY KEY, k TEXT NOT NULL);
        CREATE TABLE txt(id INTEGER PRIMARY KEY, t TEXT NOT NULL, d TEXT NOT NULL);
        CREATE TABLE map(sid TEXT NOT NULL, k TEXT NOT NULL, n TEXT NOT NULL);
        CREATE TABLE pr(c INTEGER NOT NULL, a INTEGER NOT NULL, b INTEGER NOT NULL, x INTEGER NOT NULL, PRIMARY KEY(c, a)) WITHOUT ROWID;""")
    past = past or {}
    texts, rows, ids = {}, [], {}
    for i, k in enumerate(sorted(set(progs) | set(past)), 1):
        ids[k] = i
        by_start = {}
        for a, b, t, x in list(past.get(k, [])) + list(progs.get(k, [])):
            by_start[a] = (b, texts.setdefault((t, x), len(texts) + 1))
        rows += [(i, a, *by_start[a]) for a in sorted(by_start)]
    d.executemany("INSERT INTO ch VALUES(?,?)", ((i, k) for k, i in ids.items()))
    d.executemany("INSERT INTO txt VALUES(?,?,?)", ((i, t, x) for (t, x), i in texts.items()))
    d.executemany("INSERT INTO pr VALUES(?,?,?,?)", rows)
    d.executemany("INSERT INTO map VALUES(?,?,?)", ((sid, k, clean_text(n)) for sid, (k, n) in mapping.items()))
    d.executemany("INSERT INTO info VALUES(?,?)", [("version", str(version)), ("programmes", str(len(rows))), ("channels", str(len(ids)))])
    d.executescript("CREATE UNIQUE INDEX ch_k ON ch(k); CREATE INDEX pr_a ON pr(a);")
    d.execute(f"PRAGMA user_version={GUIDE_FMT}")
    d.commit()
    ok = d.execute("PRAGMA quick_check").fetchone()[0]
    n = d.execute("SELECT count(*) FROM pr JOIN txt ON txt.id = pr.x").fetchone()[0]
    d.close()
    assert ok == "ok" and n == len(rows) and rows, "the guide file did not pass its own check"
    return Path(path).stat().st_size


HISTORY = 10  # changes files are made from each of the last 10 versions


def h64(*parts):
    return int.from_bytes(hashlib.blake2b("\x1f".join(map(str, parts)).encode(), digest_size=8).digest(), "big")


def fingerprint(version, feed, progs):
    """what a version held, compactly: each channel's programme starts + one hash per programme"""
    from array import array
    full = array("Q", sorted(h64(k, a, b, t, d) for k, lst in progs.items() for a, b, t, d in lst))
    starts = {k: array("q", sorted(p[0] for p in lst)) for k, lst in progs.items()}
    return {"version": version, "feed": feed, "full": full, "starts": starts}


def write_delta(path, head, mapping, names, progs, cur, cur_starts, base, win_from, now_ts=0):
    """programmes that have already ended are left as they are on the box (they are only history there): no changes
    are sent for them, and old ones are not deleted, except what was still on in the last 6 hours"""
    have = set(base["full"])
    keep_from = max(win_from, now_ts - 6 * 3600) if now_ts else win_from
    with gzip.open(path, "wt", encoding="utf-8", compresslevel=6, newline="\n") as o:
        o.write(head + "\n")
        for sid, (key, name) in mapping.items():
            o.write(f"M\t{sid}\t{key}\t{clean_text(name)}\n")
        for key in progs:
            o.write(f"C\t{key}\t{clean_text(names.get(key, ''))}\n")
        for key, lst in progs.items():
            for a, b, t, d in lst:
                if b > now_ts and h64(key, a, b, t, d) not in have:
                    o.write(f"P\t{key}\t{a}\t{b}\t{t}\t{d}\n")
        for key, starts in base["starts"].items():
            now_starts = cur_starts.get(key)
            if now_starts is None:
                o.write(f"X\t{key}\n")
                continue
            for a in starts:
                if a >= keep_from and a not in now_starts:
                    o.write(f"D\t{key}\t{a}\n")


def write_payload(path, head, mapping, names, progs, prev, win_from=0):
    with gzip.open(path, "wt", encoding="utf-8", compresslevel=6, newline="\n") as o:
        o.write(head + "\n")
        for sid, (key, name) in mapping.items():
            o.write(f"M\t{sid}\t{key}\t{clean_text(name)}\n")
        for key, lst in progs.items():
            o.write(f"C\t{key}\t{clean_text(names.get(key, ''))}\n")
        if prev is None:
            for key, lst in progs.items():
                for a, b, t, d in lst:
                    o.write(f"P\t{key}\t{a}\t{b}\t{t}\t{d}\n")
            return
        for key, lst in progs.items():
            old = {p[0]: p for p in prev.get(key, [])}
            new = {p[0]: p for p in lst}
            for a, p in new.items():
                if old.get(a) != p:
                    o.write(f"P\t{key}\t{p[0]}\t{p[1]}\t{p[2]}\t{p[3]}\n")
            for a in old:
                if a not in new and a >= win_from:
                    o.write(f"D\t{key}\t{a}\n")
        for key in prev:
            if key not in progs:
                o.write(f"X\t{key}\n")


def publish(feed_id, manifest, files):
    """orphan commit on the guide-feed branch: this feed's current + previous version only (no history kept)"""
    repo = os.environ.get("GITHUB_REPOSITORY")
    token = os.environ.get("GITHUB_TOKEN")
    if not repo or not token:
        log("not on GitHub: files left in guide-out/")
        return
    mask(token)
    wd = Path("feed-wd").resolve()
    shutil.rmtree(wd, ignore_errors=True)
    url = f"https://x-access-token:{token}@github.com/{repo}.git"

    def git(*a, check=True):
        return subprocess.run(["git", *a], cwd=wd, check=check, capture_output=True, text=True)

    r = subprocess.run(["git", "clone", "--depth", "1", "--branch", FEED_BRANCH, url, str(wd)], capture_output=True, text=True)
    if r.returncode != 0:
        wd.mkdir(parents=True)
        git("init", "-q")
    git("config", "user.name", "zapp-guide")
    git("config", "user.email", "zapp-guide@users.noreply.github.com")
    fd = wd / feed_id
    fd.mkdir(exist_ok=True)
    old = {}
    if (fd / "latest.json").exists():
        try:
            old = json.loads((fd / "latest.json").read_text())
        except Exception:
            old = {}
    keep = {f.name for f in files} | {"latest.json"}
    for k in ("full", "file", "delta"):   # the previous version stays, so a download already running always finishes
        if old.get(k):
            keep.add(old[k]["f"])
    for d in old.get("deltas") or []:
        keep.add(d["f"])
    for f in fd.iterdir():
        if f.name not in keep:
            f.unlink()
    for f in files:
        shutil.copy2(f, fd / f.name)
    (fd / "latest.json").write_text(json.dumps(manifest, separators=(",", ":")))   # the switch, written last
    (wd / "README.md").write_text("Encrypted guide files for Zapp. Nothing here can be read without the group key.\n")
    git("checkout", "-q", "--orphan", "new-feed")
    git("add", "-A")
    git("commit", "-q", "-m", f"guide {manifest['version']}")
    git("push", "-q", "--force", url, f"new-feed:{FEED_BRANCH}")
    log(f"published to {FEED_BRANCH}/{feed_id}")


def summary(text):
    p = os.environ.get("GITHUB_STEP_SUMMARY")
    if p:
        with open(p, "a") as o:
            o.write("### Zapp Cloud Guide\n" + text + "\n")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:
        log("FAILED: " + safe_err(e))
        tb = traceback.format_exc()
        for s in SECRETS:
            if s:
                tb = tb.replace(s, "***")
        print(re.sub(r"https?://\S+", "<link>", tb))
        summary("Build failed: " + safe_err(e) + " – the apps keep the last guide and fall back to their normal update.")
        sys.exit(1)
