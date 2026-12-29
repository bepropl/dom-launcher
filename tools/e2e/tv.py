"""Sterowanie emulatorem przez adb: pilot, odczyt ekranu, strona konfiguracji i wyniki testów."""
import json, os, re, subprocess, sys, time, urllib.request
import xml.etree.ElementTree as ET

PKG = "pl.dom.launcher"
OUT = os.environ.get("OUT", "e2e-out")
os.makedirs(OUT, exist_ok=True)
RESULTS = []


def adb(*a, binary=False, timeout=60):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=timeout)
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def key(*names, pause=0.35):
    for n in names:
        sh(f"input keyevent KEYCODE_{n}")
        time.sleep(pause)


def hold_ok():
    sh("input keyevent --longpress KEYCODE_DPAD_CENTER")
    time.sleep(1)


def nodes():
    for _ in range(4):
        raw = sh("uiautomator dump /sdcard/u.xml >/dev/null 2>&1; cat /sdcard/u.xml; rm -f /sdcard/u.xml")
        try:
            return ET.fromstring(raw[raw.index("<?xml"):])
        except (ValueError, ET.ParseError):
            time.sleep(1)
    return ET.Element("empty")


def texts(node=None):
    node = nodes() if node is None else node
    out = []
    for n in node.iter():
        for a in ("text", "content-desc"):
            if n.get(a):
                out.append(n.get(a))
    return out


def screen():
    return " | ".join(texts())


def focused():
    f = [n for n in nodes().iter() if n.get("focused") == "true"]
    return " | ".join(texts(f[-1])) if f else ""


def wait(text, seconds=30):
    end = time.time() + seconds
    while time.time() < end:
        if text in screen():
            return True
        time.sleep(1)
    return False


def shot(name):
    with open(f"{OUT}/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))


def brightness(name):
    """Udział pikseli wyraźnie jaśniejszych od czerni i średnia jasność zrzutu."""
    from PIL import Image
    shot(name)
    im = Image.open(f"{OUT}/{name}.png").convert("L").resize((480, 270))
    px = list(im.getdata())
    return sum(p > 60 for p in px) / len(px), sum(px) / len(px)


def go(target, moves, limit=14):
    """Naciska kolejne kierunki, aż kursor stanie na elemencie z tekstem target."""
    for i in range(limit):
        if target in focused():
            return True
        key(moves[min(i, len(moves) - 1)])
    ok = target in focused()
    if not ok:
        print("    kursor jest na:", focused()[:200], "| ekran:", screen()[:600])
    return ok


def check(name, ok, info=""):
    RESULTS.append(bool(ok))
    print(("OK    " if ok else "BŁĄD  ") + name + (f"  [{info}]" if info != "" else ""), flush=True)
    if not ok:
        shot("blad-%02d" % len(RESULTS))
        print("    ekran:", screen()[:900], flush=True)
        print(f"::error::{name} {info}")
    return ok


def http(url, data=None, headers=None):
    req = urllib.request.Request(url, data=None if data is None else json.dumps(data).encode(), headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def ctl(**kw):
    return http("http://127.0.0.1:9000/ctl", kw)[1]


def log():
    return http("http://127.0.0.1:9000/log")[1]


def count(kind, part=""):
    return sum(e["kind"] == kind and part in e["what"] for e in log()["log"])


class Phone:
    """Strona konfiguracji (działa, gdy na telewizorze otwarte są ustawienia Doma)."""

    def __init__(self, pin):
        adb("forward", "tcp:8765", "tcp:8765")
        self.pin = pin

    def call(self, path, data=None):
        return http("http://127.0.0.1:8765/api/" + path, data, {"X-Pin": self.pin})


def start():
    sh(f"am start -n {PKG}/.MainActivity")
    time.sleep(4)


def restart():
    sh(f"am force-stop {PKG}")
    start()


def home():
    sh(f"am start -n {PKG}/.MainActivity -a android.intent.action.MAIN")
    time.sleep(1.5)


def open_settings():
    """Zębatka → Ustawienia launchera; zwraca połączenie ze stroną w telefonie."""
    home()
    key("DPAD_UP", "DPAD_UP", "DPAD_UP", "DPAD_UP")
    if not go("Ustawienia", ["DPAD_RIGHT"], 4):
        key("DPAD_UP")
        go("Ustawienia", ["DPAD_RIGHT"], 4)
    key("DPAD_CENTER", pause=1)
    go("Ustawienia launchera", ["DPAD_UP"], 5)
    key("DPAD_CENTER", pause=2)
    m = re.search(r"PIN: (\d{3}) (\d{3})", screen())
    if not m:
        print("    brak PIN-u na ekranie:", screen()[:600])
        shot("brak-pinu")
        return None
    return Phone(m.group(1) + m.group(2))


def open_tab(name):
    home()
    key("DPAD_UP", "DPAD_UP", "DPAD_UP", "DPAD_UP")
    if "Ustawienia" in focused() or "Powiadomienia" in focused():
        key("DPAD_DOWN")
    ok = go(name, ["DPAD_LEFT", "DPAD_LEFT", "DPAD_LEFT", "DPAD_LEFT", "DPAD_RIGHT"], 9)
    key("DPAD_CENTER", pause=1.5)
    return ok


def finish():
    crash = [l for l in adb("logcat", "-d", "-b", "crash").splitlines() if l.strip()]
    check("Dom się nie wywrócił", not any(PKG in l for l in crash), "\n".join(crash[:15]))
    print(f"{sum(RESULTS)}/{len(RESULTS)} sprawdzeń przeszło")
    sys.exit(0 if RESULTS and all(RESULTS) else 1)
