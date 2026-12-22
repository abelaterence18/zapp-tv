"""Uses Zapp on a virtual TV like a person would: sets up a playlist, waits for the guide, watches, searches, updates,
restarts. Any crash, wrong screen or missing guide fails the build, and then nothing is published."""
import json, os, re, subprocess, sys, time, urllib.request, xml.etree.ElementTree as ET

PKG = "com.zapptv"
HOST = "http://127.0.0.1:8099"
KEY = "ZAPP-TESTT-TESTT-TESTT-TESTT"
APK = sys.argv[1]
SHOTS = "tvtest-shots"
os.makedirs(SHOTS, exist_ok=True)
T0 = time.time()
results = []


def log(m): print(f"[{time.time() - T0:6.1f}s] {m}", flush=True)


def adb(*a, timeout=90, check=False):
    try:
        r = subprocess.run(["adb", *a], capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return ""
    if check and r.returncode:
        raise RuntimeError(f"adb {a[0]}: {(r.stdout + r.stderr).decode(errors='replace')[:400]}")
    return r.stdout.decode(errors="replace")


def sh(c, **k): return adb("shell", c, **k)
def key(*names):
    for n in names: sh("input keyevent " + n)


def http(path): return json.loads(urllib.request.urlopen(HOST + path, timeout=300).read())


def dump():
    for _ in range(4):
        sh("rm -f /sdcard/ui.xml; uiautomator dump --compressed /sdcard/ui.xml", timeout=40)
        x = adb("exec-out", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in x:
            try: return ET.fromstring(x[x.index("<"):x.rindex(">") + 1])
            except ET.ParseError: pass
        time.sleep(1)
    return ET.Element("hierarchy")


class N:
    def __init__(s, e):
        s.text = e.get("text") or ""; s.id = (e.get("resource-id") or "").split("/")[-1]; s.focused = e.get("focused") == "true"; s.cls = e.get("class") or ""
        m = re.findall(r"-?\d+", e.get("bounds") or "[0,0][0,0]"); s.b = tuple(map(int, m))
    @property
    def mid(s): return (s.b[0] + s.b[2]) // 2, (s.b[1] + s.b[3]) // 2


def nodes(root=None): return [N(e) for e in (root if root is not None else dump()).iter("node")]


def find(id=None, text=None, cls=None, ns=None):
    for n in ns if ns is not None else nodes():
        if id and n.id != id: continue
        if text and not re.search(text, n.text, re.I): continue
        if cls and cls not in n.cls: continue
        return n


def crash_check():
    lc = adb("logcat", "-d", "-v", "brief", "*:E")
    m = re.search(r"FATAL EXCEPTION[\s\S]{0,200}?Process: com\.zapptv[\s\S]{0,2500}", lc)
    if m: raise AssertionError("Zapp crashed:\n" + m.group(0))
    if re.search(r"ANR in com\.zapptv", lc): raise AssertionError("Zapp stopped responding (ANR)")


def popups(ns):
    """closes what may appear on top (the update permission question, system messages)"""
    for t in (r"^Not Now$", r"^Later$", r"^GOT IT$", r"^Wait$"):
        n = find(text=t, ns=ns)
        if n: tap(n); return True
    return False


def wait(what, secs=60, id=None, text=None, every=1.0, pop=True):
    end = time.time() + secs
    while time.time() < end:
        ns = nodes()
        n = find(id=id, text=text, ns=ns)
        if n: return n
        crash_check()
        if pop: popups(ns)
        time.sleep(every)
    raise AssertionError(f"{what}: not on screen after {secs} s")


def tap(n):
    sh("input tap %d %d" % n.mid); time.sleep(0.6)


def type_in(id, text):
    for _ in range(3):
        n = wait("field " + id, 30, id=id); tap(n)
        if (find(id=id) or n).focused: break
    sh("input text '%s'" % text); time.sleep(0.4)
    n = find(id=id)
    if id != "pass" and text not in (n.text if n else ""): raise AssertionError(f"field {id} holds {n and n.text!r}")


def shot(name):
    with open(f"{SHOTS}/{name}.png", "wb") as o:
        o.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout)


def private(path):
    """a file of Zapp's own (the virtual TV allows it)"""
    return sh(f"su 0 cat /data/data/{PKG}/files/{path}") or sh(f"cat /data/data/{PKG}/files/{path}")


def step(name, needs_guide=False):
    def deco(f):
        t = time.time(); log(f"— {name}")
        try:
            extra = f(); crash_check()
        except Exception as e:
            log(f"FAILED: {name}: {e}")
            try: shot("failed")
            except Exception: pass
            for n in nodes():
                if n.text or n.focused: print("   ", n.id, repr(n.text)[:120], n.b, "FOCUS" if n.focused else "")
            print(adb("logcat", "-d", "-v", "time", "-t", "300", "AndroidRuntime:E", "ActivityManager:W", "SQLiteLog:E", "SQLiteDatabase:E", "System.err:W", "*:S")[-6000:])
            print("server:", http("/hits")); print("update:", private("last_update.txt")); print("cloud:", private("epgcloud/state.json"))
            results.append((name, "FAILED", str(e)[:300])); finish(1)
        results.append((name, "ok", f"{time.time() - t:.0f} s" + (f" · {extra}" if extra else "")))
        log(f"ok: {name} {extra or ''}"); return f
    return deco


def finish(code):
    p = os.environ.get("GITHUB_STEP_SUMMARY")
    api = sh("getprop ro.build.version.release").strip()
    lines = [f"### Virtual TV, Android {api}", "| Test | Result | |", "|---|---|---|"] + [f"| {a} | {'✅' if b == 'ok' else '❌'} | {c.splitlines()[0] if c else ''} |" for a, b, c in results]
    print("\n".join(lines))
    if p: open(p, "a").write("\n".join(lines) + "\n")
    sys.exit(code)


def home(): 
    sh(f"am start -n {PKG}/.ZappLauncher"); return wait("Home", 60, id="countLive")


def update_done(secs=240):
    """waits until the update that was started has finished"""
    end = time.time() + secs
    while time.time() < end:
        n = find(id="statusLine")
        if n and re.search(r"TV Guide today", n.text): return n.text
        crash_check(); popups(nodes()); time.sleep(2)
    raise AssertionError("the update did not finish")


# ---------------------------------------------------------------- the tests
@step("Install")
def _():
    adb("root"); time.sleep(3); adb("wait-for-device")
    for s in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"): sh(f"settings put global {s} 0")
    # no on-screen keyboard: it would cover the fields (the text is typed like with a real keyboard)
    for ime in sh("ime list -s -a").split(): sh("ime disable " + ime)
    adb("install", "-r", "-g", APK, timeout=240, check=True); adb("logcat", "-c")


@step("First start and playlist setup")
def _():
    sh(f"am start -n {PKG}/.ZappLauncher"); wait("Setup form", 60, id="server")
    type_in("name", "Demo"); type_in("server", "http://10.0.2.2:8099"); type_in("user", "demo"); type_in("pass", "demo")
    shot("setup")
    tap(wait("Connect button", 10, id="save")); wait("TV Guide choice", 180, id="guideCloud")


@step("Cloud Guide key")
def _():
    tap(wait("Cloud Guide card", 10, id="guideCloud")); wait("key window", 15, text="Cloud Guide key")
    sh(f"input text '{KEY}'"); time.sleep(0.5)
    tap(wait("OK button", 10, text="^OK$"))
    n = wait("Home", 60, id="countLive", text=r"\d")
    return n.text


@step("Guide arrives")
def _():
    t = update_done(); shot("home")
    return private("last_update.txt").strip().replace("\n", " · ")[:220] or t


@step("Live TV shows the guide")
def _():
    tap(wait("Live tile", 20, id="tileLive")); wait("channel list", 40, id="name", text="ZAPP TEST NEWS|DEMO CHANNEL")
    n = wait("programme name in the list", 40, id="now", text="Alpha Show"); shot("live"); return n.text


@step("Channel plays")
def _():
    n = wait("test channel", 20, id="name", text="ZAPP TEST SPORT"); tap(n); time.sleep(12)
    h = http("/hits"); assert h.get("live", 0) > 200_000, f"no video was fetched: {h}"
    shot("playing"); return f"{h['live'] // 1024} KB of video"


@step("One connection only")
def _():
    n = find(id="name", text="ZAPP PROVA UNO")
    if n: tap(n); time.sleep(6)
    m = http("/hits")["live_now"]; assert m <= 1, f"{m} streams open at once"


@step("Search and preview")
def _():
    for _ in range(4):
        if find(id="countLive"): break
        key("KEYCODE_BACK"); time.sleep(1.5)
    else: home()
    tap(wait("search button", 20, id="searchBtn")); wait("search box", 20, id="query")
    before = http("/hits").get("live", 0)
    sh("input text 'zapp%stest'"); r = wait("result", 20, id="name", text="ZAPP TEST")
    tap(r); time.sleep(8)
    assert http("/hits").get("live", 0) > before + 100_000, "the preview did not play"
    t = find(id="pvSub"); shot("search"); return t.text if t else ""


@step("Search without results stays quick")
def _():
    q = wait("search box", 10, id="query"); tap(q)
    key("KEYCODE_MOVE_END"); sh("input keyevent " + " ".join(["67"] * 12))
    t = time.time(); sh("input text 'demo%sxyzzy'"); wait("'Nothing found'", 15, text="Nothing found")
    return f"{time.time() - t:.1f} s"


@step("A film plays")
def _():
    q = wait("search box", 10, id="query"); tap(q); key("KEYCODE_MOVE_END"); sh("input keyevent " + " ".join(["67"] * 14))
    b = http("/hits").get("vod", 0); sh("input text 'demo%sfilm%s7'"); tap(wait("film", 20, id="name", text="Demo Film 7")); time.sleep(8)
    assert http("/hits").get("vod", 0) > b, "the film did not load"


@step("Guide update brings the new guide")
def _():
    key("KEYCODE_BACK"); time.sleep(1)
    if not find(id="countLive"): home()
    http("/guide?v=202601010002&tag=Beta")
    tap(wait("update button", 20, id="refreshBtn")); tap(wait("TV Guide Only", 15, id="updGuide")); time.sleep(5)
    end = time.time() + 240
    while "202601010002" not in private("epgcloud/state.json"):
        assert time.time() < end, "the new guide did not arrive"
        crash_check(); time.sleep(2)
    time.sleep(3); home(); update_done(60)
    tap(wait("Live tile", 20, id="tileLive")); n = wait("new programme names", 60, id="now", text="Beta Show"); shot("updated")
    return private("last_update.txt").strip().replace("\n", " · ")[:220]


@step("Restart keeps everything")
def _():
    sh(f"am force-stop {PKG}"); time.sleep(2); n = home(); assert re.search(r"[1-9]", n.text), "the channels are gone: " + n.text
    tap(wait("Live tile", 20, id="tileLive")); wait("programme names", 40, id="now", text="Beta Show")


@step("Settings and Error Report")
def _():
    key("KEYCODE_BACK"); time.sleep(1); key("KEYCODE_BACK"); time.sleep(1)
    if not find(id="settingsBtn"): home()
    tap(wait("settings button", 20, id="settingsBtn"))
    for _ in range(12):
        n = find(text="^About & Updates$")
        if n: break
        key("KEYCODE_DPAD_DOWN")
    tap(wait("About section", 10, text="^About & Updates$")); wait("Test Versions switch", 15, text="^Test Versions$")
    tap(wait("Error Report", 10, text="^Error Report$")); n = wait("report", 15, text="No errors recorded"); shot("report"); return ""


finish(0)
