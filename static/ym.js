/* Прямой клиент Яндекс Музыки для APK: то же, что app.py, только на телефоне.
   В Capacitor включён CapacitorHttp, поэтому fetch идёт нативно и CORS не мешает. */
(function () {
  const BASE = "https://api.music.yandex.net";
  const CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d";
  const CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300";
  const SIGN_SALT = "XGRlBW9FXlekgbPrRHuSiA";
  const uids = {};

  /* ---- md5 (для подписи ссылки на трек) ---- */
  function md5(str) {
    const s = unescape(encodeURIComponent(str));
    const K = [], S = [7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,
      4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21];
    for (let i = 0; i < 64; i++) K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 2 ** 32) >>> 0;
    const n = ((s.length + 8) >> 6) + 1, M = new Array(n * 16).fill(0);
    for (let i = 0; i < s.length; i++) M[i >> 2] |= s.charCodeAt(i) << ((i % 4) * 8);
    M[s.length >> 2] |= 0x80 << ((s.length % 4) * 8);
    M[n * 16 - 2] = s.length * 8;
    let a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
    for (let j = 0; j < M.length; j += 16) {
      let A = a0, B = b0, C = c0, D = d0;
      for (let i = 0; i < 64; i++) {
        let F, g;
        if (i < 16) { F = (B & C) | (~B & D); g = i; }
        else if (i < 32) { F = (D & B) | (~D & C); g = (5 * i + 1) % 16; }
        else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) % 16; }
        else { F = C ^ (B | ~D); g = (7 * i) % 16; }
        const tmp = D; D = C; C = B;
        const x = (A + F + K[i] + M[j + g]) | 0;
        B = (B + ((x << S[i]) | (x >>> (32 - S[i])))) | 0;
        A = tmp;
      }
      a0 = (a0 + A) | 0; b0 = (b0 + B) | 0; c0 = (c0 + C) | 0; d0 = (d0 + D) | 0;
    }
    return [a0, b0, c0, d0].map(v => [0, 8, 16, 24].map(sh => ((v >>> sh) & 255).toString(16).padStart(2, "0")).join("")).join("");
  }

  /* ---- HTTP ---- */
  function fail(msg, status) { return Object.assign(new Error(msg), { status }); }

  async function ya(token, method, path, { params, form, json } = {}) {
    let url = BASE + path;
    if (params) url += "?" + new URLSearchParams(params);
    const headers = { "X-Yandex-Music-Client": "YandexMusicAndroid/24023621", Authorization: "OAuth " + token };
    let body;
    if (form) { headers["Content-Type"] = "application/x-www-form-urlencoded"; body = new URLSearchParams(form).toString(); }
    if (json) { headers["Content-Type"] = "application/json"; body = JSON.stringify(json); }
    const r = await fetch(url, { method, headers, body });
    const d = await r.json().catch(() => ({}));
    if (r.status === 401 || r.status === 403) throw fail("Токен неверный или истёк", 401);
    if (!r.ok) throw fail((d.error && (d.error.message || d.error.name)) || "Ошибка Яндекса " + r.status, 502);
    return d.result;
  }

  async function uid(token) {
    if (!uids[token]) uids[token] = (await ya(token, "GET", "/account/status")).account.uid;
    return uids[token];
  }

  /* ---- преобразование треков (как track_json в app.py) ---- */
  const cover = (uri, size = "400x400") => uri ? "https://" + uri.replace("%%", size) : null;
  function trackJson(t) {
    if (!t) return null;
    return {
      id: String(t.id),
      title: t.title + (t.version ? ` (${t.version})` : ""),
      artists: (t.artists || []).map(a => a.name).join(", "),
      cover: cover(t.coverUri),
      duration: Math.floor((t.durationMs || 0) / 1000),
      available: !!t.available,
    };
  }
  const tracksJson = list => (list || []).map(trackJson).filter(t => t && t.available);

  async function fetchTracks(token, ids) {
    if (!ids.length) return [];
    return ya(token, "POST", "/tracks", { form: { "track-ids": ids.join(","), "with-positions": "True" } });
  }

  /* ---- вход по коду устройства ---- */
  async function oauth(path, form) {
    const r = await fetch("https://oauth.yandex.ru" + path, {
      method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: new URLSearchParams(form).toString() });
    return { status: r.status, data: await r.json().catch(() => ({})) };
  }

  /* ---- маршруты, те же что у app.py ---- */
  async function call(path, opts = {}) {
    const token = opts.token;
    const method = opts.method || "GET";
    const [p, qs] = path.split("?");
    const q = new URLSearchParams(qs || "");
    let m;

    if (p === "/device/start") {
      const { status, data } = await oauth("/device/code", { client_id: CLIENT_ID });
      if (status !== 200) throw fail(data.error_description || "Яндекс не выдал код", 502);
      return { device_code: data.device_code, user_code: data.user_code, url: data.verification_url,
        interval: data.interval || 5, expires_in: data.expires_in || 300 };
    }
    if (p === "/device/poll") {
      const code = JSON.parse(opts.body || "{}").device_code;
      const { status, data } = await oauth("/token", { grant_type: "device_code", code, client_id: CLIENT_ID, client_secret: CLIENT_SECRET });
      if (status === 200 && data.access_token) return { status: "ok", token: data.access_token };
      if (data.error === "authorization_pending" || data.error === "slow_down") return { status: "pending" };
      if (data.error === "expired_token") return { status: "expired" };
      throw fail(data.error_description || data.error || "ошибка", 400);
    }

    if (!token) throw fail("нет токена", 401);

    if (p === "/me") {
      const st = await ya(token, "GET", "/account/status");
      uids[token] = st.account.uid;
      return { name: st.account.displayName || st.account.login, login: st.account.login, plus: !!(st.plus && st.plus.hasPlus) };
    }
    if (p === "/search") {
      const text = (q.get("q") || "").trim();
      if (!text) return { tracks: [] };
      const r = await ya(token, "GET", "/search", { params: { text, nocorrect: "False", type: "track", page: 0, "playlist-in-best": "True" } });
      return { tracks: tracksJson(r && r.tracks && r.tracks.results) };
    }
    if (p === "/wave") {
      const after = q.get("after");
      const r = await ya(token, "GET", "/rotor/station/user:onyourwave/tracks", { params: after ? { queue: after } : { settings2: "True" } });
      return { tracks: tracksJson((r && r.sequence || []).map(s => s.track)), batch_id: r ? r.batchId : null };
    }
    if (p === "/wave/feedback") {
      const d = JSON.parse(opts.body || "{}");
      if (!["radioStarted", "trackStarted", "trackFinished", "skip"].includes(d.type)) throw fail("bad type", 400);
      const data = { type: d.type, timestamp: new Date().toISOString() };
      if (d.type === "radioStarted") data.from = "mobile-radio-user-onyourwave";
      if (d.track_id) data.trackId = d.track_id;
      if (d.played) data.totalPlayedSeconds = d.played;
      await ya(token, "POST", "/rotor/station/user:onyourwave/feedback",
        { params: d.batch_id ? { "batch-id": d.batch_id } : undefined, json: data });
      return { ok: true };
    }
    if (p === "/likes" || p === "/liked-ids") {
      const r = await ya(token, "GET", `/users/${await uid(token)}/likes/tracks`);
      const items = (r && r.library && r.library.tracks) || [];
      if (p === "/liked-ids") return { ids: items.map(t => String(t.id)) };
      const ids = items.slice(0, 300).map(t => t.albumId ? `${t.id}:${t.albumId}` : String(t.id));
      return { tracks: tracksJson(await fetchTracks(token, ids)) };
    }
    if ((m = p.match(/^\/like\/(.+)$/))) {
      const id = decodeURIComponent(m[1]);
      const action = method === "DELETE" ? "remove" : "add-multiple";
      await ya(token, "POST", `/users/${await uid(token)}/likes/tracks/${action}`, { form: { "track-ids": id } });
      return { ok: true };
    }
    if (p === "/playlists") {
      const list = await ya(token, "GET", `/users/${await uid(token)}/playlists/list`);
      return { playlists: (list || []).map(pl => ({ kind: pl.kind, title: pl.title, count: pl.trackCount,
        cover: cover((pl.cover && pl.cover.uri) || pl.ogImage) })) };
    }
    if ((m = p.match(/^\/playlist\/(\d+)$/))) {
      const pl = await ya(token, "GET", `/users/${await uid(token)}/playlists/${m[1]}`);
      const entries = (pl && pl.tracks) || [];
      let tracks = entries.map(e => e.track).filter(Boolean);
      if (tracks.length < entries.length) {
        tracks = await fetchTracks(token, entries.map(e => e.albumId ? `${e.id}:${e.albumId}` : String(e.id)));
      }
      return { title: pl ? pl.title : "", tracks: tracksJson(tracks) };
    }
    if ((m = p.match(/^\/stream\/(.+)$/))) {
      const id = decodeURIComponent(m[1]);
      const infos = await ya(token, "GET", `/tracks/${id}/download-info`);
      const mp3 = (infos || []).filter(i => i.codec === "mp3");
      const pool = mp3.length ? mp3 : (infos || []);
      if (!pool.length) throw fail("Трек недоступен", 404);
      const best = pool.reduce((a, b) => (b.bitrateInKbps > a.bitrateInKbps ? b : a));
      const xml = await (await fetch(best.downloadInfoUrl)).text();
      const tag = name => { const x = xml.match(new RegExp(`<${name}>([^<]*)</${name}>`)); return x ? x[1] : ""; };
      const host = tag("host"), path = tag("path"), ts = tag("ts"), s = tag("s");
      const sign = md5(SIGN_SALT + path.slice(1) + s);
      return { url: `https://${host}/get-mp3/${sign}/${ts}${path}`, kbps: best.bitrateInKbps };
    }
    throw fail("Неизвестный запрос " + p, 404);
  }

  window.YM = { call, md5 };
})();
