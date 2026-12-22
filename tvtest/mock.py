"""Stand-in IPTV provider + Zapp Cloud Guide for the automatic tests (nothing real: made-up channels, colour-bar video)."""
import http.server, json, os, subprocess, sys, threading, time, hashlib, gzip, shutil, urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT.parent / "guide"))
import build  # the real cloud builder's own file format and encryption

PORT = 8099
WORK = Path(os.environ.get("TVTEST_WORK", "tvtest-work")).resolve()
FEED = WORK / "feed"
KEY = "ZAPP-TESTT-TESTT-TESTT-TESTT"
CHANNELS = int(os.environ.get("TVTEST_CHANNELS", "6000"))
GUIDE_CH = int(os.environ.get("TVTEST_GUIDE", "6000"))
PER_CH = int(os.environ.get("TVTEST_PROGS", "60"))
hits = {}      # path kind -> bytes sent
lock = threading.Lock()
slots = {"live": 0, "max": 0}


def name_of(i):
    return ["UK: ZAPP TEST NEWS", "UK: ZAPP TEST SPORT", "IT: ZAPP PROVA UNO"][i] if i < 3 else f"UK: DEMO CHANNEL {i:05d} HD"


def video():
    WORK.mkdir(parents=True, exist_ok=True)
    ts, mp4 = WORK / "live.ts", WORK / "film.mp4"
    src = ["-f", "lavfi", "-i", "testsrc=size=640x360:rate=25", "-f", "lavfi", "-i", "sine=frequency=440"]
    enc = ["-c:v", "libx264", "-preset", "ultrafast", "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-g", "25", "-b:v", "600k", "-c:a", "aac", "-shortest"]
    if not ts.exists():
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", *src, "-t", "240", *enc, "-f", "mpegts", str(ts)], check=True)
    if not mp4.exists():
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", *src, "-t", "90", *enc, "-movflags", "+faststart", str(mp4)], check=True)


def progs(tag, chans=None):
    """half-hour programmes around now; the title says which guide version it is, so a test sees what is on screen"""
    now = int(time.time()); first = now - now % 1800 - 6 * 3600
    out = {}
    for i in range(chans or GUIDE_CH):
        out[f"c{i:06d}"] = [(first + n * 1800, first + (n + 1) * 1800, f"{tag} Show {i}-{n}", f"About show {n} on demo channel {i}. " + "Text " * (n % 12)) for n in range(PER_CH)]
    return out


def make_guide(version, tag, base=None, broken_file=False, only_classic=False):
    """publishes a guide exactly the way the cloud does"""
    aes, feed = build.key_material(KEY)
    d = FEED / feed
    d.mkdir(parents=True, exist_ok=True)
    pr = progs(tag)
    names = {k: name_of(int(k[1:])) for k in pr}
    mapping = {str(1000 + i): (f"c{i:06d}", name_of(i)) for i in range(min(CHANNELS, GUIDE_CH))}
    head = f"ZAPPGUIDE\t1\t{version}\t{int(time.time())}\t0\t0"
    plain = WORK / "full.gz"
    build.write_payload(plain, head, mapping, names, pr, None)

    def enc(src, nm):
        build.encrypt_file(src, d / nm, aes, feed, nm)
        b = (d / nm).read_bytes()
        return {"f": nm, "sha256": hashlib.sha256(b).hexdigest(), "size": len(b)}
    man = {"v": 1, "version": version, "created": int(time.time()), "host": hashlib.sha256(b"10.0.2.2").hexdigest()[:16],
           "full": enc(plain, f"full-{version}.zge"), "delta": None, "deltas": [], "coverage": 99.0, "channels": CHANNELS, "covered": len(mapping)}
    if hasattr(build, "write_guide_file") and not only_classic:
        db = WORK / "guide.db"
        size = build.write_guide_file(db, version, mapping, names, pr)
        gz = WORK / "guide.db.gz"
        with open(db, "rb") as i, gzip.open(gz, "wb", 6) as o:
            if broken_file:
                o.write(b"this is not a guide database" * 5000)
            else:
                shutil.copyfileobj(i, o)
        man["file"] = {**enc(gz, f"guide-{version}.zgd"), "plain": size, "fmt": 1}
    (d / "latest.json").write_text(json.dumps(man))
    print("guide", version, tag, {k: v["size"] for k, v in man.items() if isinstance(v, dict)}, flush=True)


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def count(self, kind, n):
        with lock:
            hits[kind] = hits.get(kind, 0) + n

    def send_json(self, o):
        b = json.dumps(o).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers()
        self.wfile.write(b)

    def send_file(self, f, kind):
        size = f.stat().st_size
        a, b = 0, size - 1
        r = self.headers.get("Range")
        if r and r.startswith("bytes="):
            x, _, y = r[6:].partition("-")
            a = int(x or 0); b = int(y) if y else size - 1
            self.send_response(206); self.send_header("Content-Range", f"bytes {a}-{b}/{size}")
        else:
            self.send_response(200)
        self.send_header("Accept-Ranges", "bytes"); self.send_header("Content-Length", str(b - a + 1)); self.end_headers()
        with open(f, "rb") as h:
            h.seek(a); left = b - a + 1
            while left > 0:
                c = h.read(min(262144, left))
                if not c:
                    break
                self.wfile.write(c); left -= len(c); self.count(kind, len(c))

    def do_HEAD(self):
        self.send_response(200); self.send_header("Content-Length", "0"); self.end_headers()

    def do_GET(self):
        try:
            self.route()
        except (BrokenPipeError, ConnectionResetError):
            pass

    def route(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        p = u.path
        if p == "/hits":
            return self.send_json({**hits, "live_now": slots["live"], "live_max": slots["max"]})
        if p == "/guide":
            make_guide(q["v"], q["tag"], broken_file=q.get("broken") == "1", only_classic=q.get("classic") == "1")
            return self.send_json({"ok": 1})
        if p.startswith("/feed/"):
            f = FEED / p[6:]
            if not f.is_file():
                self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers(); return
            self.count("feed:" + f.name.split("-")[0], 0)
            return self.send_file(f, "feed:" + f.name.split("-")[0])
        if p == "/player_api.php":
            a = q.get("action")
            if a is None:
                return self.send_json({"user_info": {"auth": 1, "status": "Active", "exp_date": str(int(time.time()) + 200 * 86400), "max_connections": "1"},
                                       "server_info": {"timezone": "Europe/Malta"}})
            if a == "get_live_categories":
                return self.send_json([{"category_id": str(c), "category_name": f"UK| DEMO {c}"} for c in range(1, 13)])
            if a == "get_vod_categories":
                return self.send_json([{"category_id": "50", "category_name": "FILMS"}])
            if a == "get_series_categories":
                return self.send_json([{"category_id": "60", "category_name": "SERIES"}])
            if a == "get_live_streams":
                return self.send_json([{"num": i + 1, "name": name_of(i), "stream_id": 1000 + i, "stream_icon": "", "epg_channel_id": "", "category_id": str(1 + i * 12 // CHANNELS), "tv_archive": 0} for i in range(CHANNELS)])
            if a == "get_vod_streams":
                return self.send_json([{"num": i, "name": f"EN - Zapp Demo Film {i} (2026)", "stream_id": 90000 + i, "stream_icon": "", "rating": "7.0", "added": "1700000000", "category_id": "50", "container_extension": "mp4"} for i in range(300)])
            if a == "get_series":
                return self.send_json([{"num": i, "name": f"EN - Zapp Demo Series {i}", "series_id": 70000 + i, "cover": "", "rating": "8", "category_id": "60", "last_modified": "1700000000"} for i in range(100)])
            if a == "get_series_info":
                return self.send_json({"info": {"name": "Zapp Demo Series"}, "seasons": [], "episodes": {"1": [{"id": str(80000 + n), "episode_num": n, "title": f"Episode {n}", "container_extension": "mp4", "season": 1, "info": {}} for n in range(1, 4)]}})
            return self.send_json({})
        if p.startswith("/live/"):
            with lock:
                slots["live"] += 1; slots["max"] = max(slots["max"], slots["live"])
            try:
                self.send_response(200); self.send_header("Content-Type", "video/mp2t"); self.send_header("Connection", "close"); self.end_headers()
                data = (WORK / "live.ts").read_bytes(); rate = len(data) / 240; t0 = time.time(); sent = 0
                while sent < len(data):
                    allowed = int((time.time() - t0) * rate + rate * 4)
                    if sent >= allowed:
                        time.sleep(0.05); continue
                    c = data[sent:min(allowed, sent + 65536)]
                    self.wfile.write(c); sent += len(c); self.count("live", len(c)); self.count("live:" + p.rsplit("/", 1)[-1].split(".")[0], len(c))
            finally:
                self.close_connection = True
                with lock:
                    slots["live"] -= 1
            return
        if p.startswith("/movie/") or p.startswith("/series/"):
            return self.send_file(WORK / "film.mp4", "vod")
        self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers()


def main():
    video()
    shutil.rmtree(FEED, ignore_errors=True)
    make_guide("202601010001", "Alpha")
    print("ready", flush=True)
    http.server.ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()


if __name__ == "__main__":
    main()
