"""Aktualizacja 3: tryb gościa i reszta uwag."""
from tv import *
from setup import setup

ctl(providers=[{"provider_id": 8, "provider_name": "Netflix", "logo_path": None, "display_priority": 1},
               {"provider_id": 337, "provider_name": "Disney Plus", "logo_path": None, "display_priority": 2}],
    provider_movies={"1001": 337, "1003": 337, "1070": 337, "2001": 337})
phone = setup()


def playing():
    """Link, z którym otwarta jest aplikacja na wierzchu."""
    out = sh("dumpsys activity activities | grep -E 'Intent \\{' | head -3")
    m = re.search(r"dat=(\S+)", out)
    return m.group(1) if m else out.strip()[:200]


# ---- Zwykły telewizor ----
time.sleep(10)
ctl(clear_log=True)
time.sleep(75)
n = count("seerr", "GET /media")
check("zamówiony, ale niepobierany tytuł nie odpytuje Seerr co 30 s", n <= 1, f"{n} zapytań w 75 s")

phone.call("library", {"action": "follow", "id": 2005, "type": "TV", "caughtUp": False})
phone.call("library", {"action": "watched", "id": 2005, "s": 1, "e": 2})
open_tab("Seriale")
go("Serial 2005", ["DPAD_DOWN", "DPAD_DOWN", "DPAD_RIGHT"], 12)
key("DPAD_CENTER", pause=4)
check("serial z NAS-a otwiera się w Emby", "Oglądaj w Emby" in screen(), screen()[:200])
go("3. Odcinek 3", ["DPAD_DOWN"], 6)
key("DPAD_CENTER", pause=1.5)
check("menu odcinka proponuje Emby", "Oglądaj w Emby" in screen(), screen()[:300])
key("DPAD_CENTER", pause=4)
check("otwiera się właśnie ten odcinek", "s2005-1-3" in playing(), playing())
# 20 minut później (w wersji testowej 20 s): pytanie, czy obejrzany.
time.sleep(20)
home()
check("po powrocie z Emby pyta „Obejrzeliście…?”", wait("Obejrzeliście 3. odcinek 1. sezonu?", 8), screen()[:300])
key("DPAD_CENTER", pause=2)
phone = open_settings()
check("odpowiedź się zapisuje", [s for s in phone.call("library")[1]["shows"] if s["id"] == 2005][0]["watched"]["e"] == 3)

# ---- Telewizor gościa: bez Seerr, serwisów nikt nie zaznaczył ----
phone.call("save", {"seerrUrl": "", "secrets": {"seerr_key": "-"}})
phone.call("providers", {"providers": []})
phone.call("save", {"guestMode": True, "guestEmbyProfile": "Goscie"})
time.sleep(12)
home()
check("Start gościa: „Kontynuuj” z jego profilu", wait("Zaczęty Goscie", 20) and "Zaczęty Dom" not in screen(), screen()[:300])
check("obok zasłony", "Zasłony są otwarte" in screen())
shot("gosc-start")
check("„Kontynuuj” da się wybrać pilotem", go("Zaczęty Goscie", ["DPAD_UP", "DPAD_LEFT"], 5), focused())
key("DPAD_DOWN", pause=1)
check("i wrócić do aplikacji", focused() != "" and "Zaczęty" not in focused(), focused())

open_tab("Filmy")
wait("#1", 30)
s = screen()
go("Film 1006", ["DPAD_DOWN"], 4)  # drugi rząd wystaje poza ekran
s += screen()
shot("gosc-filmy")
wanted = ["Film 1001", "Film 1003", "Film 1006", "Film 1070"]
check("ranking: zainstalowany serwis i Emby", all(w in s for w in wanted), s[:500])
check("ranking: bez tytułów z serwisów, których tu nie ma", "Film 1000" not in s and "Film 1002" not in s and "Film 1005" not in s, s[:500])
check("ranking: numery od nowa", all(f"#{i}" in s for i in (1, 2, 3, 4)) and "#5" not in s, re.findall(r"#\d+", s))
# Wyszukiwarka: film z Emby i film, którego tu nie ma.
# Bez ponownego wchodzenia w Filmy: przy przewiniętej liście odczyt ekranu gubi napisy zakładek.
go("⌕", ["DPAD_UP"], 5)
key("DPAD_CENTER", pause=2)
sh("input text film")
time.sleep(7)
key("BACK", pause=2)  # chowa klawiaturę, inaczej strzałki chodzą po niej
check("wyniki wyszukiwania", wait("Wyniki", 10), screen()[:300])
shot("gosc-szukaj")
go("Film 1006", ["DPAD_DOWN"], 4)
key("DPAD_CENTER", pause=4)
s = screen()
check("film z NAS-a: „Oglądaj w Emby”", "Oglądaj w Emby" in s and "Oglądaj w Netflix" not in s, s[:300])
key("BACK", pause=1.5)
go("Film 1007", ["DPAD_RIGHT"], 3)
key("DPAD_CENTER", pause=4)
s = screen()
shot("gosc-niedostepny")
check("niedostępny film: bez „Oglądaj”", "Nie do obejrzenia na tym telewizorze" in s and "▶" not in s, s[:300])
check("kursor nie ginie", "Wróć" in focused(), focused())
key("DPAD_CENTER", pause=1.5)
check("„Wróć” zamyka podgląd", "Nie do obejrzenia" not in screen())

open_tab("Seriale")
s = screen()
check("ranking seriali też przefiltrowany", "Serial 2001" in s and "Serial 2005" in s and "Serial 2000" not in s, s[:400])

# Po starcie nic z głównego profilu.
ctl(clear_log=True)
sh(f"am force-stop {PKG}")
start()
time.sleep(8)
check("po starcie Dom nie pyta o główny profil", count("emby", "/id-Dom") == 0 and count("emby") > 0, count("emby"))
check("po starcie od razu ekran gościa", "Zaczęty Goscie" in screen() and "Do obejrzenia" not in screen(), screen()[:300])

# Profil gościa zniknął z Emby.
ctl(users=["Dom"], clear_log=True)
sh(f"am force-stop {PKG}")
start()
time.sleep(10)
check("bez profilu gościa nie ma danych domowników", count("emby", "/id-Dom") == 0 and "Zaczęty Dom" not in screen(), screen()[:300])
finish()
