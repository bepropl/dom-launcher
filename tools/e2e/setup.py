"""Pierwsze uruchomienie: adresy udawanych serwerów i klucze wpisane przez stronę w telefonie."""
from tv import *

HOST = "http://10.0.2.2:9000"


def setup():
    start()
    check("Dom startuje", wait("Do obejrzenia", 40))
    shot("start")
    phone = open_settings()
    check("ustawienia i PIN", phone is not None)
    code, _ = phone.call("save", {"embyUrl": HOST, "seerrUrl": HOST, "haUrl": HOST, "idleMinutes": 0,
                                  "secrets": {"tmdb_key": "test", "emby_key": "e", "seerr_key": "s", "ha_token": "t", "guest_pin": "1234"}})
    check("zapis połączeń z telefonu", code == 200, code)
    phone.call("ha/config", {"weather": "weather.dom", "insideTemp": "sensor.temp", "persons": ["person.a", "person.b"], "rooms": {"1": ["light.salon"]},
                             "curtainCover": "cover.gosc", "curtainTime": "input_datetime.gosc", "curtainPlan": "input_boolean.gosc"})
    phone.call("providers", {"providers": [{"id": 8, "name": "Netflix"}]})
    return phone
