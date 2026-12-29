"""Udawane serwery do testów Doma na emulatorze: TMDB (/3), Emby (/emby), Seerr (/api/v1) i Home Assistant (WebSocket).

Sterowanie: POST /ctl z polami stanu (np. {"tmdb_down": true}); GET /log zwraca zapytania z czasem.
"""
import asyncio, json, time
from aiohttp import web, WSMsgType

S = {
    "tmdb_down": False, "emby_down": False, "delay": 0.0,
    "seerr": {"MOVIE:1003": 3, "MOVIE:1004": 3, "TV:2005": 5}, "after_scan": {"MOVIE:1004": 5},
    "provider_movies": {}, "users": ["Dom", "Goscie"], "emby_movies": [1006], "emby_shows": [2005],
}
LOG, HA_CONNECTS, HA_SOCKETS, HA_CMDS = [], [], set(), []
ACTIVE = {"now": 0, "max": 0}
PROVIDERS = [{"provider_id": 8, "provider_name": "Netflix", "logo_path": None, "display_priority": 1}]
STATES = {
    "light.salon": "on", "sensor.temp": "21", "weather.dom": "sunny", "person.a": "home", "person.b": "not_home",
    "cover.gosc": "open", "input_datetime.gosc": "07:30:00", "input_boolean.gosc": "off",
    **{f"sensor.licznik_{i}": "0" for i in range(200)},
}


def log(kind, what):
    LOG.append({"t": time.time(), "kind": kind, "what": what})


def movie(i):
    return {"id": i, "media_type": "movie", "title": f"Film {i}", "release_date": "2024-01-01", "overview": "Opis", "vote_average": 7.0,
            "poster_path": None, "backdrop_path": None, "genres": [{"name": "Dramat"}], "runtime": 100}


def tv(i):
    return {"id": i, "media_type": "tv", "name": f"Serial {i}", "first_air_date": "2024-01-01", "overview": "Opis", "vote_average": 7.0,
            "poster_path": None, "backdrop_path": None, "genres": [{"name": "Dramat"}], "status": "Returning Series", "networks": [],
            "seasons": [{"season_number": 1, "episode_count": 8, "air_date": "2024-01-01"}],
            "last_episode_to_air": {"season_number": 1, "episode_number": 8, "air_date": "2024-02-20"}, "next_episode_to_air": None}


def offers(kind, i):
    """Domyślnie parzyste tytuły są na Netflixie; provider_movies pozwala to zmienić."""
    p = S["provider_movies"].get(str(i), 8 if i % 2 == 0 else None)
    flat = [x for x in PROVIDERS if x["provider_id"] == p]
    return {"results": {"PL": {"flatrate": flat}} if flat else {}}


async def tmdb(req):
    path = req.path[2:]
    log("tmdb", path)
    ACTIVE["now"] += 1
    ACTIVE["max"] = max(ACTIVE["max"], ACTIVE["now"])
    try:
        if S["delay"]:
            await asyncio.sleep(S["delay"])
        if S["tmdb_down"]:
            return web.json_response({}, status=503)
        return web.json_response(tmdb_answer(path, req.query))
    finally:
        ACTIVE["now"] -= 1


def tmdb_answer(path, q):
    p = path.strip("/").split("/")
    page = int(q.get("page", 1))
    if p[0] == "trending":
        base, make = (1000, movie) if p[1] == "movie" else (2000, tv)
        return {"results": [make(base + (page - 1) * 20 + n) for n in range(20)] if page <= 5 else []}
    if p[0] == "discover":
        base, make = (1000, movie) if p[1] == "movie" else (2000, tv)
        want = int(q.get("with_watch_providers", 0))
        return {"results": [make(i) for i in range(base, base + 40) if any(x["provider_id"] == want for x in offers(p[1], i)["results"].get("PL", {}).get("flatrate", []))][:10]}
    if p[0] == "search":
        return {"results": [movie(1006), movie(1007), tv(2005)]}
    if p[0] == "watch":
        return {"results": PROVIDERS}
    if p[0] == "collection":
        return {"name": "Seria", "parts": []}
    i, make = int(p[1]), movie if p[0] == "movie" else tv
    if len(p) == 2:
        o = make(i)
        o["watch/providers"] = offers(p[0], i)
        o["recommendations"], o["credits"], o["videos"] = {"results": []}, {"cast": []}, {"results": []}
        return o
    if p[2] == "watch":
        return offers(p[0], i)
    if p[2] == "season":
        if len(p) > 4:
            return {"results": []}
        return {"episodes": [{"episode_number": n, "name": f"Odcinek {n}", "air_date": "2024-01-0%d" % n, "runtime": 45, "overview": ""} for n in range(1, 9)]}
    if p[2] == "images":
        return {"posters": []}
    if p[2] == "external_ids":
        return {"wikidata_id": None}
    return {"results": []}


def emby_movie(i, user=None):
    o = {"Id": f"m{i}", "Type": "Movie", "Name": f"Film {i}", "ProductionYear": 2024, "ProviderIds": {"Tmdb": str(i)}, "RunTimeTicks": 60000000000}
    if user:
        o["Name"] = f"Zaczęty {user}"
        o["UserData"] = {"PlayedPercentage": 40.0, "PlaybackPositionTicks": 24000000000}
    return o


async def emby(req):
    path = req.path[len("/emby"):]
    log("emby", path + ("?" + req.query["AnyProviderIdEquals"] if "AnyProviderIdEquals" in req.query else ""))
    if S["emby_down"]:
        return web.json_response({}, status=503)
    p = path.strip("/").split("/")
    if path == "/Users":
        return web.json_response([{"Id": f"id-{u}", "Name": u, "Policy": {}} for u in S["users"]])
    if path == "/System/Info/Public":
        return web.json_response({"Id": "serwer"})
    if p[0] == "Shows" and p[-1] == "Episodes":
        n = int(req.query["Season"])
        return web.json_response({"Items": [{"Id": f"{p[1]}-{n}-{e}", "Type": "Episode", "ParentIndexNumber": n, "IndexNumber": e} for e in range(1, 9)]})
    if p[0] == "Shows":
        return web.json_response({"Items": []})
    if p[0] == "Users" and p[-1] == "Resume":
        return web.json_response({"Items": [emby_movie(1050 if p[1] == "id-Dom" else 1051, p[1][3:])]})
    if p[0] == "Users" and p[-1] == "Latest":
        return web.json_response([emby_movie(i) for i in S["emby_movies"]] if req.query.get("IncludeItemTypes") == "Movie" else [])
    if p[0] == "Users" and p[-1] == "Items":
        want = req.query.get("AnyProviderIdEquals")
        kinds = req.query.get("IncludeItemTypes", "")
        items = [emby_movie(i) for i in S["emby_movies"] if "Movie" in kinds and (not want or want == f"tmdb.{i}")]
        items += [{"Id": f"s{i}", "Type": "Series", "Name": f"Serial {i}", "ProviderIds": {"Tmdb": str(i)}} for i in S["emby_shows"] if "Series" in kinds and (not want or want == f"tmdb.{i}")]
        return web.json_response({"Items": items, "TotalRecordCount": len(items)})
    return web.json_response({"Items": []})


def media(key):
    kind, i = key.split(":")
    return {"id": int(i), "tmdbId": int(i), "mediaType": "movie" if kind == "MOVIE" else "tv", "status": S["seerr"][key],
            "mediaAddedAt": "2024-05-01T10:00:00.000Z", "requests": [{"id": int(i) + 50000}], "downloadStatus": [], "seasons": []}


async def seerr(req):
    path = req.path[len("/api/v1"):]
    log("seerr", f"{req.method} {path}")
    p = path.strip("/").split("/")
    if req.method == "DELETE":
        for k in list(S["seerr"]):
            if p[0] == "media" and k.endswith(":" + p[1]):
                S["seerr"].pop(k)
        return web.Response(status=204)
    if path.endswith("/run"):
        S["seerr"].update({k: v for k, v in S["after_scan"].items() if k in S["seerr"]})
        return web.json_response({})
    if path == "/settings/jobs":
        return web.json_response([{"id": "radarr-scan", "running": False}, {"id": "sonarr-scan", "running": False}])
    if path == "/media":
        r = [media(k) for k in S["seerr"]]
        return web.json_response({"pageInfo": {"results": len(r)}, "results": r})
    if path == "/request":
        b = await req.json()
        S["seerr"][("MOVIE" if b["mediaType"] == "movie" else "TV") + f":{b['mediaId']}"] = 3
        return web.json_response({}, status=201)
    if p[0] in ("movie", "tv"):
        k = ("MOVIE:" if p[0] == "movie" else "TV:") + p[1]
        return web.json_response({"id": int(p[1]), **({"mediaInfo": media(k)} if k in S["seerr"] else {})})
    if path == "/status":
        return web.json_response({"version": "test"})
    return web.json_response({"results": []})


def state(e):
    return {"entity_id": e, "state": STATES[e], "attributes": {"friendly_name": e, **({"unit_of_measurement": "°C"} if e == "sensor.temp" else {})}}


async def ha(req):
    ws = web.WebSocketResponse()
    await ws.prepare(req)
    HA_CONNECTS.append(time.time())
    HA_SOCKETS.add(ws)
    ws.subs = {}
    await ws.send_json({"type": "auth_required"})
    try:
        async for m in ws:
            if m.type != WSMsgType.TEXT:
                break
            d = json.loads(m.data)
            HA_CMDS.append(d)
            t = d["type"]
            if t == "auth":
                await ws.send_json({"type": "auth_ok"})
            elif t == "get_states":
                await ws.send_json({"id": d["id"], "type": "result", "success": True, "result": [state(e) for e in STATES]})
            else:
                if t in ("subscribe_events", "subscribe_trigger"):
                    ws.subs[d["id"]] = d
                if t == "unsubscribe_events":
                    ws.subs.pop(d["subscription"], None)
                await ws.send_json({"id": d["id"], "type": "result", "success": True, "result": None})
    finally:
        HA_SOCKETS.discard(ws)
    return ws


async def ha_change(entity, value):
    """Wysyła zmianę tak jak HA: do zdarzeń state_changed i do wyzwalaczy z tą encją."""
    STATES[entity] = value
    sent = 0
    for ws in list(HA_SOCKETS):
        for i, d in ws.subs.items():
            if d["type"] == "subscribe_events" and d.get("event_type") == "state_changed":
                await ws.send_json({"id": i, "type": "event", "event": {"event_type": "state_changed", "data": {"entity_id": entity, "new_state": state(entity)}}})
                sent += 1
            if d["type"] == "subscribe_trigger" and entity in d["trigger"]["entity_id"]:
                await ws.send_json({"id": i, "type": "event", "event": {"variables": {"trigger": {"platform": "state", "entity_id": entity, "to_state": state(entity)}}}})
                sent += 1
    return sent


async def ha_notify(data):
    for ws in list(HA_SOCKETS):
        for i, d in ws.subs.items():
            if d.get("event_type") == "dom_launcher_notify":
                await ws.send_json({"id": i, "type": "event", "event": {"event_type": "dom_launcher_notify", "data": data}})


async def ctl(req):
    b = await req.json()
    out = {}
    if b.pop("ha_kick", False):
        for ws in list(HA_SOCKETS):
            await ws.close()
    if "ha_set" in b:
        out["sent"] = sum([await ha_change(e, v) for e, v in b.pop("ha_set").items()])
    if "ha_notify" in b:
        await ha_notify(b.pop("ha_notify"))
    if "providers" in b:
        PROVIDERS[:] = b.pop("providers")
    if b.pop("clear_log", False):
        LOG.clear(); HA_CMDS.clear(); ACTIVE["max"] = 0
    S.update(b)
    return web.json_response(out)


async def get_log(req):
    return web.json_response({"log": LOG, "ha_connects": HA_CONNECTS, "ha_cmds": HA_CMDS, "max_parallel": ACTIVE["max"], "state": S})


app = web.Application()
app.router.add_route("*", "/3/{x:.*}", tmdb)
app.router.add_route("*", "/emby/{x:.*}", emby)
app.router.add_route("*", "/api/v1/{x:.*}", seerr)
app.router.add_get("/api/websocket", ha)
app.router.add_post("/ctl", ctl)
app.router.add_get("/log", get_log)
if __name__ == "__main__":
    web.run_app(app, port=9000, print=None)
