"""Aktualizacja 1: poprawki błędów."""
from tv import *
from setup import setup

phone = setup()
time.sleep(8)

# 1. Połączenie z HA wraca po ok. 5 s także po wielu zerwaniach.
for _ in range(5):
    ctl(ha_kick=True)
    n = len(log()["ha_connects"])
    for _ in range(80):
        if len(log()["ha_connects"]) > n:
            break
        time.sleep(1)
    time.sleep(1)
t = log()["ha_connects"][-5:]
gaps = [round(b - a, 1) for a, b in zip(t, t[1:])]
check("HA: przerwy po zerwaniu nie rosną", len(gaps) == 4 and max(gaps) < 12, gaps)

# 3. Zły plik kopii niczego nie kasuje; uszkodzony plik na telewizorze też nie.
phone.call("library", {"action": "follow", "id": 1000, "type": "TV", "caughtUp": False})
phone.call("library", {"action": "watched", "id": 1000, "s": 1, "e": 2})
code, body = phone.call("import", {"json": "{\"shows\": []}"})
lib = phone.call("library")[1]
check("zła kopia odrzucona, lista cała", code == 500 and len(lib["shows"]) == 1, body)
print("    komunikat:", body.get("error"))

# 2. Bez sieci zostają poprzednie listy, a Dom sam próbuje znowu.
open_tab("Filmy")
check("Filmy są na ekranie", wait("Film 1000", 40))
phone = open_settings()
ctl(tmdb_down=True, clear_log=True)
phone.call("providers", {"providers": [{"id": 8, "name": "Netflix"}]})
time.sleep(12)
open_tab("Filmy")
check("bez odpowiedzi TMDB filmy zostają", "Film 1000" in screen(), count("tmdb", "/trending"))
ctl(tmdb_down=False, clear_log=True)
ok = False
for _ in range(140):
    if count("tmdb", "/trending"):
        ok = True
        break
    time.sleep(1)
check("Dom sam ponawia odświeżenie", ok)
time.sleep(5)

# 8. Film o numerze obserwowanego serialu (1000) nie jest „obserwowany”.
open_tab("Filmy")
go("Film 1000", ["DPAD_DOWN", "DPAD_DOWN", "DPAD_LEFT"], 6)
key("DPAD_CENTER", pause=3)
s = screen()
check("film nie udaje obserwowanego serialu", "Oglądaj" in s and "Następny:" not in s and "W „Dalej”" not in s, s[:300])

# 4. Wygaszacz przy otwartym podglądzie: podgląd znika.
key("BACK", pause=1)
phone = open_settings()
phone.call("save", {"idleMinutes": 1})
phone.call("library", {"action": "unlist", "id": 1, "type": "MOVIE"})
open_tab("Filmy")
go("Film 1000", ["DPAD_DOWN", "DPAD_DOWN", "DPAD_LEFT"], 6)
key("DPAD_CENTER", pause=3)
bright, _ = brightness("podglad-przed")
time.sleep(66)
dark, mean = brightness("podglad-wygaszacz")
check("wygaszacz zasłania podgląd tytułu", dark < bright and dark < 0.06, f"jasnych {bright:.3f} → {dark:.3f}")
# 7. „Czarny ekran po 1 h” (w wersji testowej godzina = 1 min).
key("DPAD_DOWN", pause=1.5)
key("BACK", pause=1)
phone = open_settings()
key("DPAD_DOWN")
print("    ustawienia:", screen()[-500:])
found = go("1 h", ["DPAD_DOWN"], 25) or go("1 h", ["DPAD_LEFT"], 6)
if found:
    key("DPAD_CENTER", pause=1)
check("ustawiono czarny ekran po 1 h", "Czarny ekran po 1 h" in screen())
open_tab("Start")
time.sleep(75)
d1, m1 = brightness("wygaszacz")
time.sleep(60)
d2, m2 = brightness("czarny-po-1h")
check("po 1 h ekran jest czarny", d2 == 0 and m2 < 9 and m1 > m2, f"średnia {m1:.2f} → {m2:.2f}")
key("DPAD_DOWN", pause=2)
check("pilot budzi ekran", "Filmy" in screen())

# 6. i 5. Menu plakatu: pobieranie i anulowanie na NAS.
phone = open_settings()
phone.call("save", {"idleMinutes": 0})
open_tab("Filmy")
go("Film 1000", ["DPAD_DOWN", "DPAD_DOWN", "DPAD_LEFT"], 6)
hold_ok()
check("menu plakatu ma „Pobierz na NAS”", "Pobierz na NAS" in screen(), screen()[:300])
go("Pobierz na NAS", ["DPAD_DOWN"], 8)
key("DPAD_CENTER", pause=1.5)
check("pyta o potwierdzenie", "Pobrać „Film 1000” na NAS?" in screen())
key("DPAD_CENTER", pause=3)
check("zamówienie doszło do Seerr", count("seerr", "POST /request") == 1)


def cancel(title):
    ctl(clear_log=True)
    go(title, ["DPAD_RIGHT"], 8)
    hold_ok()
    go("Anuluj pobieranie", ["DPAD_DOWN"], 8)
    key("DPAD_CENTER", pause=1.5)
    key("DPAD_CENTER", pause=5)


cancel("Film 1003")
check("niepobrany film: anulowanie działa", count("seerr", "DELETE /media/1003/file") == 1, [e["what"] for e in log()["log"] if e["kind"] == "seerr"])
cancel("Film 1004")
check("film pobrany przed chwilą: nic nie skasowano", count("seerr", "DELETE") == 0 and count("seerr", "/run") == 1, [e["what"] for e in log()["log"] if e["kind"] == "seerr"])

# 3b. Uszkodzony plik listy po odcięciu prądu.
sh(f"am force-stop {PKG}")
start()
sh(f"am force-stop {PKG}")
adb("root"); time.sleep(3); adb("wait-for-device")
f = f"/data/data/{PKG}/files/library.json"
size = sh(f"stat -c %s {f}").strip()
sh(f"truncate -s 60 {f}")
print("    plik listy:", size, "→", sh(f"stat -c %s {f}").strip())
start()
phone = open_settings()
check("po uszkodzeniu pliku lista seriali wraca", len(phone.call("library")[1]["shows"]) == 1)
finish()
