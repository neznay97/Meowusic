/* Трекерные модули (MOD, XM, IT, S3M…) через libopenmpt — официальная сборка для браузера, лицензия BSD
   (openmpt/LICENSE-libopenmpt.txt). Модуль целиком переводим в WAV и отдаём обычному плееру:
   так работают перемотка, эквалайзер, плеер в шторке и Android Auto. */
const ModPlay = (() => {
  let lib = null, mem = null, loading = null;

  function load() {
    if (loading) return loading;
    loading = new Promise((resolve, reject) => {
      const fail = e => { loading = null; reject(e instanceof Error ? e : new Error("Не загрузился проигрыватель модулей")); };
      window.libopenmpt = {
        locateFile: p => "openmpt/" + p,
        // wasm грузим сами, чтобы достать память библиотеки (она не выставлена наружу)
        instantiateWasm(info, done) {
          fetch("openmpt/libopenmpt.wasm").then(r => r.arrayBuffer())
            .then(b => WebAssembly.instantiate(b, info))
            .then(({ instance }) => {
              mem = Object.values(instance.exports).find(v => v instanceof WebAssembly.Memory)
                || Object.values(info).flatMap(o => Object.values(o || {})).find(v => v instanceof WebAssembly.Memory);
              done(instance);
            }).catch(fail);
          return {};
        },
        onRuntimeInitialized() { lib = window.libopenmpt; resolve(lib); },
        print() {}, printErr() {},
      };
      const s = document.createElement("script");
      s.src = "openmpt/libopenmpt.js";
      s.onerror = () => fail();
      document.head.appendChild(s);
    });
    return loading;
  }

  const u8 = () => new Uint8Array(mem.buffer);
  function cstr(s) {
    const b = new TextEncoder().encode(s + "\0"), p = lib._malloc(b.length);
    u8().set(b, p); return p;
  }
  function jsstr(p) {
    if (!p) return "";
    const h = u8(); let e = p; while (h[e]) e++;
    return new TextDecoder().decode(h.subarray(p, e));
  }
  function meta(m, key) {
    const k = cstr(key), p = lib._openmpt_module_get_metadata(m, k);
    lib._free(k);
    const s = jsstr(p); if (p) lib._openmpt_free_string(p);
    return s.trim();
  }

  function wav(pcm, rate) {
    const head = new DataView(new ArrayBuffer(44)), n = pcm.length * 2;
    const w = (o, s) => { for (let i = 0; i < 4; i++) head.setUint8(o + i, s.charCodeAt(i)); };
    w(0, "RIFF"); head.setUint32(4, 36 + n, true); w(8, "WAVE"); w(12, "fmt ");
    head.setUint32(16, 16, true); head.setUint16(20, 1, true); head.setUint16(22, 2, true);
    head.setUint32(24, rate, true); head.setUint32(28, rate * 4, true); head.setUint16(32, 4, true); head.setUint16(34, 16, true);
    w(36, "data"); head.setUint32(40, n, true);
    return new Blob([head, pcm], { type: "audio/wav" });
  }

  /** bytes модуля → { url: blob WAV, duration, title, type } */
  async function render(buf) {
    await load();
    const L = lib, data = new Uint8Array(buf);
    const p = L._malloc(data.length); u8().set(data, p);
    const m = L._openmpt_module_create_from_memory2(p, data.length, 0, 0, 0, 0, 0, 0, 0);
    L._free(p);
    if (!m) throw new Error("Это не модуль или он повреждён");
    try {
      L._openmpt_module_set_repeat_count(m, 0);                     // один раз, без бесконечного повтора
      const full = L._openmpt_module_get_duration_seconds(m) || 0;
      const dur = Math.min(full || 600, 20 * 60);                   // очень длинные режем на 20 минутах
      const rate = dur > 8 * 60 ? 32000 : 44100;                    // длинным — чуть ниже частота, чтобы влезло в память
      const total = Math.ceil(dur * rate);
      const pcm = new Int16Array(total * 2);
      const N = 4096, fp = L._malloc(N * 2 * 4);
      let pos = 0, t0 = performance.now();
      try {
        while (pos < total) {
          const got = L._openmpt_module_read_interleaved_float_stereo(m, rate, Math.min(N, total - pos), fp);
          if (!got) break;
          const f = new Float32Array(mem.buffer, fp, got * 2), o = pos * 2;
          for (let i = 0; i < got * 2; i++) { const v = f[i]; pcm[o + i] = (v > 1 ? 1 : v < -1 ? -1 : v) * 32767; }
          pos += got;
          if (performance.now() - t0 > 30) { await new Promise(r => setTimeout(r)); t0 = performance.now(); }   // не морозим экран
        }
      } finally { L._free(fp); }
      return {
        url: URL.createObjectURL(wav(pcm.subarray(0, pos * 2), rate)),
        duration: pos / rate,
        title: meta(m, "title"), artist: meta(m, "artist"), type: meta(m, "type").toUpperCase(),
      };
    } finally { L._openmpt_module_destroy(m); }
  }

  return { load, render };
})();
