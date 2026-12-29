"""Aktualizacja 2: szybkość."""
from tv import *
from setup import setup

NETFLIX = {"providers": [{"id": 8, "name": "Netflix"}]}


def settle(quiet=4, limit=120):
    """Czeka, aż Dom przestanie pytać TMDB."""
    last, since = -1, time.time()
    end = time.time() + limit
    while time.time() < end:
        n = count("tmdb")
        if n != last:
            last, since = n, time.time()
        elif time.time() - since > quiet:
            return
        time.sleep(0.5)


phone = setup()
for i in (2001, 2003, 2005, 2007):
    phone.call("library", {"action": "follow", "id": i, "type": "TV", "caughtUp": False})
    phone.call("library", {"action": "watched", "id": i, "s": 1, "e": 3})
settle()

# Pełne odświeżenie pyta równolegle.
ctl(clear_log=True, delay=0.2)
phone.call("providers", NETFLIX)
settle()
l = log()
times = [e["t"] for e in l["log"] if e["kind"] == "tmdb"]
took, serial = times[-1] - times[0] + 0.2, len(times) * 0.2
check("odświeżenie pyta TMDB równolegle", 3 <= l["max_parallel"] <= 10 and took < serial / 2, f"{len(times)} zapytań w {took:.1f} s (po kolei: {serial:.1f} s), naraz {l['max_parallel']}")

# Zmiany na liście z telefonu nie uruchamiają pełnego odświeżenia; seria zmian serwisów skleja się.
ctl(clear_log=True)
for e in range(1, 6):
    phone.call("library", {"action": "watched", "id": 2001, "s": 1, "e": e})
settle()
check("zmiana na liście bez pełnego odświeżenia", count("tmdb", "/trending") == 0, f"{count('tmdb')} zapytań na 5 zmian")
check("zmiana jest zapisana", [s for s in phone.call("library")[1]["shows"] if s["id"] == 2001][0]["watched"]["e"] == 5)
ctl(clear_log=True)
for _ in range(6):
    phone.call("providers", NETFLIX)
settle()
check("6 zmian naraz to najwyżej 2 odświeżenia", count("tmdb", "/trending/movie") <= 4, count("tmdb", "/trending/movie") / 2)
ctl(delay=0)

# HA: tylko wybrane encje.
r = ctl(ha_set={f"sensor.licznik_{i}": "5" for i in range(50)})
check("zmiany niewybranych encji nie przychodzą", r["sent"] == 0, r)
r = ctl(ha_set={"sensor.temp": "25"})
home()
check("zmiana wybranej encji jest na ekranie", r["sent"] == 1 and wait("25°", 8), r)
phone = open_settings()
ctl(ha_set={"light.salon": "off"})
phone.call("ha/config", {"persons": ["person.a"]})
time.sleep(3)
a, b = ctl(ha_set={"person.b": "home"})["sent"], ctl(ha_set={"person.a": "not_home"})["sent"]
check("po zmianie wyboru subskrypcja się zmienia", (a, b) == (0, 1), (a, b))
ha = phone.call("ha")[1]
check("strona w telefonie nadal widzi wszystkie encje", any(x["id"] == "person.b" and x["state"] == "home" for x in ha["persons"]), ha["persons"])
ctl(ha_notify={"title": "Próba", "message": "Dzień dobry", "seconds": 8})
check("powiadomienia z HA działają", wait("Dzień dobry", 6))

# Po starcie bez TMDB listy są od razu.
settle()
ctl(tmdb_down=True, delay=3, clear_log=True)
restart()
open_tab("Filmy")
check("po starcie Filmy są od razu", "Film 1000" in screen(), f"zapytań /trending: {count('tmdb', '/trending')}")
check("szybki powrót nie pobiera wszystkiego od nowa", count("tmdb", "/trending") == 0)
ctl(tmdb_down=False, delay=0)

# Podgląd tytułu i powrót: domek żyje dalej.
go("Film 1000", ["DPAD_DOWN", "DPAD_DOWN", "DPAD_LEFT"], 6)
key("DPAD_CENTER", pause=3)
check("podgląd się otwiera", "Oglądaj" in screen())
key("BACK", pause=1)
check("kursor wraca na plakat", "Film 1000" in focused() or "#1" in focused(), focused())
open_tab("Start")
time.sleep(3)
from PIL import Image, ImageChops
shot("domek-1"); time.sleep(3); shot("domek-2")
a, b = (Image.open(f"{OUT}/domek-{i}.png").convert("L").crop((900, 250, 1900, 800)) for i in (1, 2))
diff = sum(p > 12 for p in ImageChops.difference(a, b).getdata())
check("domek się rusza po zamknięciu podglądu", diff > 500, diff)

# Powrót z innej aplikacji: ile klatek się zacięło (tylko informacja, emulator nie ma prawdziwej karty graficznej).
sh("am start -a android.settings.SETTINGS"); time.sleep(3)
sh(f"dumpsys gfxinfo {PKG} reset >/dev/null")
home(); time.sleep(3)
print("   ", [x.strip() for x in sh(f"dumpsys gfxinfo {PKG}").splitlines() if "Total frames" in x or "Janky frames:" in x])
check("po powrocie aplikacje są na Starcie", "Wszystkie" in screen())
finish()
