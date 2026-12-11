"""Guide entries for event channels, read from the channel's own name.

"EPL 01: 19:30 Manchester City vs Leeds United"  ->  19:30-21:30 "Manchester City vs Leeds United"
(plus a "Coming up" entry before it). Names without a time, or saying "No Event", give nothing.
"""
import re
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

import norm

_NO_EVENT = re.compile(r"(?i)\b(no\s*event|off\s*air|offline|no\s*stream|coming\s*soon|tba|tbc|not\s*live|no\s*match|no\s*games?)\b")
_TIME = re.compile(r"(?<![\d:])([01]?\d|2[0-3])[:.hH]([0-5]\d)(?!\d)(?:\s*([AaPp])\.?\s*[Mm]\.?)?")
_TIME_AMPM = re.compile(r"(?<![\d:])(1[0-2]|0?[1-9])\s*([AaPp])\.?\s*[Mm]\.?(?![a-z])")
_TZ = re.compile(r"(?i)\b(ET|EST|EDT|PT|PST|PDT|CT|CST|CDT|MT|CET|CEST|GMT|BST|UTC|UK|IT|ES|DE|FR)\b")
_DATE_DM = re.compile(r"(?<!\d)(\d{1,2})[/.-](\d{1,2})(?:[/.-](\d{2,4}))?(?!\d)")
_DATE_ISO = re.compile(r"(?<!\d)(20\d\d)-(\d{1,2})-(\d{1,2})(?!\d)")
_MONTHS = {m: i + 1 for i, m in enumerate(["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"])}
_DATE_MON = re.compile(r"(?i)(?<![a-z])(\d{1,2})(?:st|nd|rd|th)?\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*|(?<![a-z])(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?\s+(\d{1,2})(?:st|nd|rd|th)?(?!\d)")
# the channel's own label before the event: "EPL 01:", "DAZN 3 |", "PPV 12 -", "Sky Sports Event 1:"
_LABEL = re.compile(r"^\s*[^:|]{0,40}?\b\d{1,3}\s*[:|\-–]\s*")
_VS = re.compile(r"(?i)\s(vs\.?|v|x|-|–|@)\s")

TZ_LABEL = {
    "ET": "America/New_York", "EST": "America/New_York", "EDT": "America/New_York",
    "PT": "America/Los_Angeles", "PST": "America/Los_Angeles", "PDT": "America/Los_Angeles",
    "CT": "America/Chicago", "CST": "America/Chicago", "CDT": "America/Chicago", "MT": "America/Denver",
    "CET": "Europe/Berlin", "CEST": "Europe/Berlin", "GMT": "Europe/London", "BST": "Europe/London",
    "UK": "Europe/London", "UTC": "UTC", "IT": "Europe/Rome", "ES": "Europe/Madrid", "DE": "Europe/Berlin", "FR": "Europe/Paris",
}
TZ_COUNTRY = {
    "GB": "Europe/London", "IE": "Europe/Dublin", "IT": "Europe/Rome", "ES": "Europe/Madrid", "DE": "Europe/Berlin",
    "AT": "Europe/Vienna", "CH": "Europe/Zurich", "FR": "Europe/Paris", "BE": "Europe/Brussels", "NL": "Europe/Amsterdam",
    "PT": "Europe/Lisbon", "US": "America/New_York", "CA": "America/Toronto", "MT": "Europe/Malta", "GR": "Europe/Athens",
    "TR": "Europe/Istanbul", "PL": "Europe/Warsaw", "RO": "Europe/Bucharest", "SE": "Europe/Stockholm", "NO": "Europe/Oslo",
    "DK": "Europe/Copenhagen", "FI": "Europe/Helsinki", "AU": "Australia/Sydney", "ARB": "Asia/Riyadh", "AE": "Asia/Dubai",
    "BR": "America/Sao_Paulo", "MX": "America/Mexico_City", "IN": "Asia/Kolkata", "ZA": "Africa/Johannesburg",
}

DURATION = [  # (pattern, minutes)
    (re.compile(r"(?i)cricket|test match"), 480),
    (re.compile(r"(?i)golf|masters|open championship|ryder"), 360),
    (re.compile(r"(?i)boxing|ufc|mma|fight night|wwe|aew|bellator"), 240),
    (re.compile(r"(?i)\bnfl\b|\bnba\b|\bnhl\b|\bmlb\b|baseball|basketball|american football|tennis|darts|snooker"), 180),
    (re.compile(r"(?i)\bf1\b|formula|motogp|grand prix|nascar|indycar|race"), 150),
    (re.compile(r"(?i)epl|premier league|serie a|la ?liga|bundesliga|ligue 1|champions league|europa|uefa|fa cup|efl|football|soccer|calcio|futbol|\bmls\b|\bspl\b|rugby"), 120),
]


def _duration(text):
    for rx, mins in DURATION:
        if rx.search(text):
            return mins
    return 150


def _clean(t):
    t = re.sub(r"[\[\](){}]", " ", t)
    t = re.sub(r"\s*[|•]\s*", " ", t)
    t = re.sub(r"^\s*[-–:@,.]+\s*|\s*[-–:@,.]+\s*$", "", t)
    return re.sub(r"\s{2,}", " ", t).strip()


def parse(name, category, now_utc, win_from, win_to):
    """[(start, stop, title, desc)] in epoch seconds, or [] when the name holds no scheduled event."""
    raw = name.strip()
    if not raw or _NO_EVENT.search(raw):
        return []
    country, rest = norm.split_country(raw, category)
    for k, v in norm.SUPERSCRIPT.items():
        rest = rest.replace(k, " ")
    rest = rest.strip()

    m = _TIME.search(rest)
    ampm = None
    if m:
        h, mi = int(m.group(1)), int(m.group(2))
        ampm = m.group(3)
    else:
        m = _TIME_AMPM.search(rest)
        if not m:
            return []
        h, mi, ampm = int(m.group(1)), 0, m.group(2)
    if ampm:
        h = h % 12 + (12 if ampm.lower() == "p" else 0)

    # title: the text around the time, without the channel's own label ("EPL 01:")
    before, after = rest[:m.start()], rest[m.end():]
    after_tz = _TZ.match(after.strip())
    tz_label = after_tz.group(1).upper() if after_tz else None
    if after_tz:
        after = after.strip()[after_tz.end():]
    title = _clean(after)
    pre = _clean(_LABEL.sub("", before))
    if len(re.sub(r"[^A-Za-z]", "", title)) < 3:
        title = pre
    elif _VS.search(" " + pre + " ") and not _VS.search(" " + title + " "):
        title = pre
    # dates written in the name are not part of the title
    for rx in (_DATE_ISO, _DATE_MON, _DATE_DM):
        title = _clean(rx.sub(" ", title))
    if len(re.sub(r"[^A-Za-z]", "", title)) < 3:
        return []

    zone = TZ_LABEL.get(tz_label or "") or TZ_COUNTRY.get(country) or "Europe/London"
    tz = ZoneInfo(zone)
    local_now = now_utc.astimezone(tz)

    day = None
    md = _DATE_ISO.search(rest)
    try:
        if md:
            day = datetime(int(md.group(1)), int(md.group(2)), int(md.group(3)))
        else:
            mm = _DATE_MON.search(rest)
            if mm:
                d, mon = (mm.group(1), mm.group(2)) if mm.group(1) else (mm.group(4), mm.group(3))
                day = datetime(local_now.year, _MONTHS[mon.lower()[:3]], int(d))
            else:
                dm = _DATE_DM.search(rest.replace(m.group(0), " "))
                if dm and int(dm.group(2)) <= 12 and int(dm.group(1)) <= 31:
                    y = int(dm.group(3)) if dm.group(3) else local_now.year
                    if y < 100:
                        y += 2000
                    day = datetime(y, int(dm.group(2)), int(dm.group(1)))
        # a date without a year that is far in the past means next year (around New Year)
        if day is not None and (local_now.replace(tzinfo=None) - day).days > 180:
            day = day.replace(year=day.year + 1)
    except ValueError:
        day = None

    if day is not None:
        start_local = datetime(day.year, day.month, day.day, h, mi, tzinfo=tz)
    else:
        start_local = local_now.replace(hour=h, minute=mi, second=0, microsecond=0)
        # a time long gone today belongs to tomorrow ("01:30" seen in the evening)
        if start_local < local_now - timedelta(hours=6):
            start_local += timedelta(days=1)
    start = int(start_local.timestamp())
    stop = start + _duration(raw + " " + category) * 60
    if stop <= win_from or start >= win_to:
        return []
    hhmm = start_local.strftime("%H:%M")
    out = []
    pre_from = max(win_from, start - 18 * 3600)
    if pre_from < start:
        out.append((pre_from, start, f"Coming up: {title}", f"Starts at {hhmm}"))
    out.append((start, stop, title, f"Live event • {hhmm}"))
    return out
