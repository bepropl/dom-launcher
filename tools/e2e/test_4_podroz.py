"""Tryb podróżny: kamper na wynajem i „Nasz wyjazd”."""
from tv import *
from setup import setup

ctl(providers=[{"provider_id": 8, "provider_name": "Netflix", "logo_path": None, "display_priority": 1},
               {"provider_id": 337, "provider_name": "Disney Plus", "logo_path": None, "display_priority": 2}],
    provider_movies={"1001": 337, "1003": 337, "2001": 337})
phone = setup()
HOME_THINGS = ("W domu", "Na zewnątrz", "Osoby", "Emby (NAS)", "HA", "NAS", "Wszystkie", "Brak")


def unlock():
    """Zębatka → Autoryzuj → PIN z pilota → Ustawienia launchera."""
    home()
    go("Ustawienia", ["DPAD_UP"], 6)
    key("DPAD_CENTER", pause=1.5)
    go("Autoryzuj", ["DPAD_DOWN"], 4)
    key("DPAD_CENTER", pause=1.5)
    key("1", "2", "3", "4")
    time.sleep(1)
    check("po PIN-ie kursor jest w menu", "Ustawienia launchera" in focused(), focused())
    key("DPAD_CENTER", pause=2)
    m = re.search(r"PIN: (\d{3}) (\d{3})", screen())
    check("kod i PIN do strony widać od razu", m is not None)
    return Phone(m.group(1) + m.group(2)) if m else None


def offline(on):
    """Emulator ma też Ethernet, więc samo wyłączenie Wi-Fi nie odcina internetu."""
    if on:
        print(adb("root").strip())
        adb("wait-for-device")
        time.sleep(2)
        sh("svc wifi disable; svc data disable; ip link set eth0 down")
        time.sleep(4)
        if "0% packet loss" in re.sub(r"\b100% packet loss", "", sh("ping -c 1 -W 2 10.0.2.2")):
            # Bez roota: odcięcie sieci samemu Domowi.
            print(sh(f"cmd connectivity set-chain3-enabled true; cmd connectivity set-package-networking-enabled false {PKG}"))
        print(sh("id -u; ip -br addr; ping -c 1 -W 2 10.0.2.2 2>&1 | tail -3"))
    else:
        sh(f"cmd connectivity set-package-networking-enabled true {PKG}; cmd connectivity set-chain3-enabled false")
        sh("ip link set eth0 up; svc wifi enable; svc data enable")
        time.sleep(15)


def confirm(option):
    """Okienko z pytaniem: pierwsze jest „Anuluj”."""
    check("pyta o potwierdzenie", "Anuluj" in focused(), focused())
    go(option, ["DPAD_DOWN"], 3)
    key("DPAD_CENTER", pause=3)


# ---- Salon: listy i Wi-Fi, kopia do pliku ----
phone.call("library", {"action": "follow", "id": 2005, "type": "TV", "caughtUp": False})
phone.call("library", {"action": "watched", "id": 2005, "s": 1, "e": 2})
phone.call("library", {"action": "list", "id": 1001, "type": "MOVIE"})
phone.call("save", {"guest": {"ssid": "Dom-Goscie", "security": "WPA"}, "secrets": {"guest_wifi": "tajne-haslo"}})
backup = json.dumps(phone.call("export")[1])
check("kopia z salonu ma listy", "Serial 2005" in backup and "Film 1001" in backup)

# ---- Włączenie na telewizorze ----
go("Podróżny", ["DPAD_UP"], 6)
key("DPAD_CENTER", pause=1.5)
shot("podroz-pytanie")
confirm("Włącz i usuń")
s = phone.call("state")[1]
check("tryb podróżny włączony", s["mode"] == "TRAVEL", s["mode"])
check("kursor zostaje w ustawieniach", "Podróżny" in focused(), focused())
gone = [k for k in ("ha_token", "emby_key", "seerr_key", "guest_wifi") if s["secrets"][k]]
check("klucze do domu usunięte, PIN i TMDB zostają", not gone and s["secrets"]["guest_pin"] and s["secrets"]["tmdb_key"], s["secrets"])
check("adresy i Wi-Fi usunięte", not (s["haUrl"] or s["embyUrl"] or s["seerrUrl"] or s["guest"]["ssid"]), s)
check("listy usunięte", not phone.call("library")[1]["shows"] and not phone.call("library")[1]["watchlist"])
phone.call("save", {"haUrl": "http://10.0.2.2:9000", "secrets": {"ha_token": "t"}})
s = phone.call("state")[1]
check("kluczy do domu nie da się tu wpisać", not s["haUrl"] and not s["secrets"]["ha_token"])
check("list nie da się wczytać bez „Naszego wyjazdu”", phone.call("import", {"json": backup})[0] == 500)
connects = len(log()["ha_connects"])
ctl(clear_log=True)

# ---- Co widzi najemca ----
home()
time.sleep(3)
s = screen()
shot("podroz-start")
check("Start: same aplikacje", "Emby" in s and "Disney+" in s and "Do obejrzenia" not in s and not any(t in s.replace("Emby", "") for t in HOME_THINGS), s[:400])
check("kursor jest na aplikacji", focused() in ("YouTube", "Emby", "Disney+"), focused())
hold_ok()
key("DPAD_RIGHT", pause=1)
check("aplikacji nie da się przestawić", "Przesuwasz" not in screen())
open_tab("Filmy")
check("Filmy: ranking", wait("Film 1001", 40))
s = screen()
shot("podroz-filmy")
go("Film 1003", ["DPAD_DOWN"], 4)  # drugi rząd wystaje poza ekran
s += screen()
check("tylko z zainstalowanych aplikacji", "Film 1003" in s and not any(f"Film {i}" in s for i in (1000, 1002, 1006)), s[:400])
go("Film 1001", ["DPAD_UP"], 5)
key("DPAD_CENTER", pause=4)
s = screen()
check("podgląd: oglądanie bez list", "Oglądaj w Disney Plus" in s and "Do obejrzenia" not in s and "Obejrzany" not in s and "NAS" not in s, s[:300])
open_tab("Seriale")
check("Seriale: bez obserwowanych", wait("Serial 2001", 20) and "Obserwowane" not in screen() and "2005" not in screen(), screen()[:300])

home()
go("Ustawienia", ["DPAD_UP"], 6)
key("DPAD_CENTER", pause=1.5)
s = screen()
shot("podroz-zebatka")
check("bez PIN-u tylko Wi-Fi", "Sieć Wi-Fi telewizora" in s and "Autoryzuj" in s and "Ustawienia launchera" not in s and "Ustawienia Androida" not in s, s[:300])
check("kursor na Wi-Fi", "Sieć Wi-Fi" in focused(), focused())
key("DPAD_CENTER", pause=4)
top = sh("dumpsys activity activities | grep -E 'ResumedActivity' | head -1").strip()
check("otwierają się ustawienia sieci", PKG not in top and "ettings" in top, top)
shot("podroz-wifi")
key("BACK", pause=2)

home()
go("Ustawienia", ["DPAD_UP"], 6)
key("DPAD_CENTER", pause=1.5)
go("Autoryzuj", ["DPAD_DOWN"], 4)
key("DPAD_CENTER", pause=1.5)
key("9", "9", "9", "9")
time.sleep(1)
check("zły PIN nie wpuszcza", "Ustawienia launchera" not in screen() and focused() != "", focused())
key("BACK", pause=1)
check("Dom nie pyta domowych serwerów", count("emby") == 0 and count("seerr") == 0 and len(log()["ha_connects"]) == connects)

# ---- „Nasz wyjazd” ----
phone = unlock()
check("„Nasz wyjazd” jest za PIN-em", phone is not None and go("Włącz „Nasz wyjazd”", ["DPAD_DOWN"], 6), focused())
key("DPAD_CENTER", pause=2)
check("kursor zostaje na przycisku", "Nasz wyjazd" in focused(), focused())
shot("podroz-ustawienia")
code, _ = phone.call("import", {"json": backup})
lib = phone.call("library")[1]
check("listy z salonu wczytane", code == 200 and [x["id"] for x in lib["shows"]] == [2005] and [x["id"] for x in lib["watchlist"]] == [1001], code)
home()
check("Start: nowe odcinki Waszych seriali", wait("Nowe odcinki Waszych seriali", 10) and "Serial 2005" in screen(), screen()[:300])
shot("wyjazd-start")
check("kartę da się wybrać pilotem", go("Serial 2005", ["DPAD_UP"], 4), focused())
open_tab("Do obejrzenia")
check("„Do obejrzenia” z salonu", wait("Film 1001", 10) and "NAS" not in screen(), screen()[:300])
shot("wyjazd-lista")
home()
go("Ustawienia", ["DPAD_UP"], 6)
key("DPAD_CENTER", pause=1.5)
check("na wyjeździe zębatka dalej za PIN-em", "Ustawienia launchera" not in screen() and "Autoryzuj" in screen(), screen()[:200])
key("BACK", pause=1)

phone = unlock()
go("Wyłącz „Nasz wyjazd”", ["DPAD_DOWN"], 6)
key("DPAD_CENTER", pause=1.5)
confirm("Wyłącz i usuń listy")
lib = phone.call("library")[1]
check("po wyjeździe listy znikają", not lib["shows"] and not lib["watchlist"] and not lib["history"])
home()
check("najemca nic po Was nie widzi", "2005" not in screen() and "Do obejrzenia" not in screen(), screen()[:300])

# ---- Bez internetu ----
ctl(clear_log=True)
restart()
time.sleep(6)
check("po włączeniu nie pobiera rankingu od nowa", count("tmdb", "/trending") == 0, count("tmdb"))
ctl(clear_log=True)
offline(True)
restart()
open_tab("Filmy")
s = screen()
shot("podroz-bez-sieci")
check("ikona pokazuje brak sieci", "Brak sieci" in s, s[:200])
check("bez internetu filmy dalej są, bez błędów", "Film 1001" in s and "nie odpowiada" not in s and "Brak połączenia" not in s and "2005" not in s, s[:300])
go("Film 1001", ["DPAD_DOWN"], 5)
key("DPAD_CENTER", pause=4)
s = screen()
check("podgląd bez internetu mówi po ludzku", "Brak połączenia z internetem" in s and "Spróbuj ponownie" in focused(), s[:300])
check("naprawdę nie było internetu", count("tmdb") == 0, count("tmdb"))
offline(False)
key("DPAD_CENTER", pause=5)
check("po powrocie internetu działa", wait("Oglądaj w Disney Plus", 20), screen()[:300])

# ---- Powrót do domu ----
phone = unlock()
go("Domowy", ["DPAD_UP"], 8)
key("DPAD_CENTER", pause=2)
check("tryb domowy wraca", phone.call("state")[1]["mode"] == "HOME")
home()
check("są wszystkie zakładki", wait("Do obejrzenia", 10) and "Wszystkie" in screen(), screen()[:300])
finish()
