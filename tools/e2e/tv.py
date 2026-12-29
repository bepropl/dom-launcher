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


def shot(name, small=True):
    with open(f"{OUT}/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))
    if small:
        # Mały podgląd w dzienniku testu.
        import base64, io
        from PIL import Image
        b = io.BytesIO()
        Image.open(f"{OUT}/{name}.png").convert("RGB").resize((640, 360)).save(b, "JPEG", quality=45)
        print(f"ZRZUT {name} {base64.b64encode(b.getvalue()).decode()}", flush=True)


def brightness(name):
    """Udział pikseli wyraźnie jaśniejszych od czerni i średnia jasność zrzutu."""
    from PIL import Image
    shot(name, small=False)
    im = Image.open(f"{OUT}/{name}.png").convert("L").resize((480, 270))
    px = list(im.getdata())
    return sum(p > 60 for p in px) / len(px), sum(px) / len(px)


def box(n):
    x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", n.get("bounds", "[0,0][0,0]")))
    return x1, y1, x2, y2


def go(target, moves=("DPAD_DOWN",), limit=14):
    """Prowadzi kursor strzałkami do elementu z tekstem target; gdy go nie widać, naciska kolejne moves."""
    last, stuck, hidden, across, trace = None, 0, 0, None, []
    for _ in range(limit + 8):
        tree = nodes()
        f = [n for n in tree.iter() if n.get("focused") == "true"]
        here = f[-1] if f else None
        trace.append(" | ".join(texts(here))[:30] if here is not None else "(nic)")
        if here is not None and target in " | ".join(texts(here)):
            return True
        found = [n for n in tree.iter() if n.get("focusable") == "true" and target in " | ".join(texts(n))]
        if here is None or not found:
            if hidden >= limit:
                break
            # Schował się przy przewijaniu rzędu: dalej w tę samą stronę.
            key(across or moves[min(hidden, len(moves) - 1)])
            hidden += 1
            continue
        a, b = box(here), box(min(found, key=lambda n: (box(n)[2] - box(n)[0]) * (box(n)[3] - box(n)[1])))
        stuck = stuck + 1 if a == last else 0
        last = a
        dx, dy = (b[0] + b[2]) - (a[0] + a[2]), (b[1] + b[3]) - (a[1] + a[3])
        level = min(a[3], b[3]) > max(a[1], b[1])
        across = "DPAD_RIGHT" if dx > 0 else "DPAD_LEFT"
        along = "DPAD_DOWN" if dy > 0 else "DPAD_UP"
        key(across if level != (stuck % 2 == 1) else along)
    print("    droga kursora:", " > ".join(trace))
    print("    kursor jest na:", focused()[:200], "| ekran:", screen()[:600])
    shot("kursor")
    return False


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
    go("Ustawienia", ["DPAD_UP"], 6)
    key("DPAD_CENTER", pause=1.5)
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
    ok = go(name, ["DPAD_UP"], 6)
    key("DPAD_CENTER", pause=1.5)
    return ok


def finish():
    crash = [l for l in adb("logcat", "-d", "-b", "crash").splitlines() if l.strip()]
    check("Dom się nie wywrócił", not any(PKG in l for l in crash), "\n".join(crash[:15]))
    print(f"{sum(RESULTS)}/{len(RESULTS)} sprawdzeń przeszło")
    sys.exit(0 if RESULTS and all(RESULTS) else 1)
