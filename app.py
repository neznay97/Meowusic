"""Meowsic: свой интерфейс поверх аккаунтов Яндекс Музыки.

Каждый входит под своим аккаунтом; на одном устройстве можно держать несколько профилей.
Запуск:  python app.py   ->  http://localhost:8765  (и по локальной сети)
"""
import threading
from functools import wraps

import requests
from flask import Flask, jsonify, request, send_from_directory
from yandex_music import Client
from yandex_music.exceptions import UnauthorizedError, YandexMusicError

app = Flask(__name__, static_folder="static", static_url_path="")

_clients: dict[str, Client] = {}
_lock = threading.Lock()


def get_client() -> Client:
    token = request.headers.get("X-Token")
    if not token:
        raise UnauthorizedError("no token")
    with _lock:
        client = _clients.get(token)
        if client is None:
            client = Client(token).init()
            _clients[token] = client
    return client


def api(fn):
    @wraps(fn)
    def wrapper(*a, **kw):
        try:
            return fn(get_client(), *a, **kw)
        except UnauthorizedError:
            return jsonify(error="Токен неверный или истёк"), 401
        except YandexMusicError as e:
            return jsonify(error=str(e)), 502
    return wrapper


def cover(uri, size="400x400"):
    return f"https://{uri.replace('%%', size)}" if uri else None


def track_json(t):
    if t is None:
        return None
    return {
        "id": str(t.id),
        "title": t.title + (f" ({t.version})" if t.version else ""),
        "artists": ", ".join(a.name for a in (t.artists or [])),
        "cover": cover(t.cover_uri),
        "duration": (t.duration_ms or 0) // 1000,
        "available": bool(t.available),
    }


def tracks_json(tracks):
    return [j for j in (track_json(t) for t in tracks) if j and j["available"]]


@app.get("/")
def index():
    return send_from_directory("static", "index.html")


# ---------- вход по коду устройства (без ручного копирования токена) ----------
# Публичный client_id/secret официального приложения Яндекс Музыки:
# только он даёт токен с доступом к музыке.
YM_CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"
YM_CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300"
WAVE_FROM = "mobile-radio-user-onyourwave"


@app.post("/api/device/start")
def device_start():
    r = requests.post("https://oauth.yandex.ru/device/code",
                      data={"client_id": YM_CLIENT_ID}, timeout=15)
    d = r.json()
    if r.status_code != 200:
        return jsonify(error=d.get("error_description", "Яндекс не выдал код")), 502
    return jsonify(device_code=d["device_code"], user_code=d["user_code"],
                   url=d["verification_url"], interval=d.get("interval", 5),
                   expires_in=d.get("expires_in", 300))


@app.post("/api/device/poll")
def device_poll():
    code = (request.get_json(silent=True) or {}).get("device_code")
    if not code:
        return jsonify(error="нет device_code"), 400
    r = requests.post("https://oauth.yandex.ru/token", data={
        "grant_type": "device_code", "code": code,
        "client_id": YM_CLIENT_ID, "client_secret": YM_CLIENT_SECRET}, timeout=15)
    d = r.json()
    if r.status_code == 200 and d.get("access_token"):
        return jsonify(status="ok", token=d["access_token"])
    err = d.get("error")
    if err in ("authorization_pending", "slow_down"):
        return jsonify(status="pending")
    if err == "expired_token":
        return jsonify(status="expired")
    return jsonify(status="error", error=d.get("error_description", err or "ошибка")), 400


@app.get("/api/me")
@api
def me(c: Client):
    acc = c.me.account
    plus = bool(c.me.plus and c.me.plus.has_plus)
    return jsonify(name=acc.display_name or acc.login, login=acc.login, plus=plus)


@app.get("/api/search")
@api
def search(c: Client):
    q = request.args.get("q", "").strip()
    if not q:
        return jsonify(tracks=[])
    res = c.search(q, type_="track")
    tracks = res.tracks.results if res and res.tracks else []
    return jsonify(tracks=tracks_json(tracks))


@app.get("/api/wave")
@api
def wave(c: Client):
    queue = request.args.get("after") or None
    res = c.rotor_station_tracks("user:onyourwave", queue=queue)
    tracks = [s.track for s in (res.sequence if res else [])]
    return jsonify(tracks=tracks_json(tracks), batch_id=res.batch_id if res else None)


@app.post("/api/wave/feedback")
@api
def wave_feedback(c: Client):
    """Сообщаем Яндексу, что слушаем: без этого волна каждый раз стартует одинаково."""
    d = request.get_json(silent=True) or {}
    kind = d.get("type")
    if kind not in ("radioStarted", "trackStarted", "trackFinished", "skip"):
        return jsonify(error="bad type"), 400
    c.rotor_station_feedback(
        "user:onyourwave", kind,
        from_=WAVE_FROM if kind == "radioStarted" else None,
        batch_id=d.get("batch_id"),
        track_id=d.get("track_id"),
        total_played_seconds=d.get("played"),
    )
    return jsonify(ok=True)


@app.get("/api/likes")
@api
def likes(c: Client):
    liked = c.users_likes_tracks()
    ids = [t.track_id for t in (liked.tracks if liked else [])][:300]
    tracks = c.tracks(ids) if ids else []
    return jsonify(tracks=tracks_json(tracks))


@app.get("/api/liked-ids")
@api
def liked_ids(c: Client):
    liked = c.users_likes_tracks()
    return jsonify(ids=[str(t.id) for t in (liked.tracks if liked else [])])


@app.post("/api/like/<track_id>")
@api
def like(c: Client, track_id):
    c.users_likes_tracks_add(track_id)
    return jsonify(ok=True)


@app.delete("/api/like/<track_id>")
@api
def unlike(c: Client, track_id):
    c.users_likes_tracks_remove(track_id)
    return jsonify(ok=True)


@app.get("/api/playlists")
@api
def playlists(c: Client):
    pls = c.users_playlists_list()
    return jsonify(playlists=[{
        "kind": p.kind,
        "title": p.title,
        "count": p.track_count,
        "cover": cover(p.cover.uri if p.cover and p.cover.uri else p.og_image),
    } for p in pls])


@app.get("/api/playlist/<int:kind>")
@api
def playlist(c: Client, kind):
    pl = c.users_playlists(kind)
    tracks = [s.track for s in pl.fetch_tracks()] if pl else []
    return jsonify(title=pl.title if pl else "", tracks=tracks_json(tracks))


@app.get("/api/stream/<track_id>")
@api
def stream(c: Client, track_id):
    infos = c.tracks_download_info(track_id)
    mp3 = [i for i in infos if i.codec == "mp3"] or infos
    if not mp3:
        return jsonify(error="Трек недоступен"), 404
    best = max(mp3, key=lambda i: i.bitrate_in_kbps)
    return jsonify(url=best.get_direct_link(), kbps=best.bitrate_in_kbps)


PX_HOSTS = (".yandex.net", ".yandex.ru", ".vkuseraudio.net", ".vk.ru", ".vk.com", ".userapi.com")


@app.get("/px")
def px():
    """Посредник для эквалайзера: тот же поток, но со своего адреса (иначе Web Audio молчит)."""
    from urllib.parse import urlparse
    from flask import Response
    u = request.args.get("u", "")
    host = urlparse(u).hostname or ""
    if not u.startswith("https://") or not ("." + host).endswith(PX_HOSTS):
        return "", 400
    h = {"User-Agent": "Mozilla/5.0"}
    if request.headers.get("Range"):
        h["Range"] = request.headers["Range"]
    r = requests.get(u, headers=h, stream=True, timeout=30)
    keep = {k: v for k, v in r.headers.items() if k.lower() in ("content-type", "content-length", "content-range", "accept-ranges")}
    keep.setdefault("Accept-Ranges", "bytes")
    return Response(r.iter_content(64 * 1024), status=r.status_code, headers=keep)


if __name__ == "__main__":
    app.run(host="0.0.0.0", port=8765, threaded=True)
