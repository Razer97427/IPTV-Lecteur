// Lecteur Android natif (Media3 / ExoPlayer) piloté depuis la page. Il se fait passer pour l'élément <video> du lecteur :
// on remplace (sur cette instance seulement) paused, currentTime, duration, buffered, playbackRate, error, play et pause,
// et l'on envoie les mêmes événements (waiting, playing, timeupdate…). Le reste du lecteur n'a rien à savoir.

/** Vrai quand l'appli tourne sur Android avec le lecteur natif (absent sur macOS, Windows, iOS). */
export function nativeAvailable() {
  try {
    return Boolean(window.IPTVNative && window.IPTVNative.available());
  } catch {
    return false;
  }
}

const RESIZE = { contain: 0, cover: 1, fill: 2 };

/**
 * @param {HTMLVideoElement} video
 * @param {HTMLElement} root  élément .player (rendu transparent pendant la lecture)
 * @param {{url:string, format:string, ua:string, resize:number, onError:(e:{code:number,name:string,msg:string})=>void, onAudio?:(list:any[])=>void}} o
 */
export function attachNativeEngine(video, root, o) {
  const N = window.IPTVNative;
  const st = { pos: 0, dur: -1, buf: 0, want: true, rate: 1, phase: "idle", meta: false, error: null, dead: false };
  const fire = (n) => video.dispatchEvent(new Event(n));
  const def = (prop, desc) => Object.defineProperty(video, prop, { configurable: true, ...desc });

  def("paused", { get: () => !st.want });
  def("currentTime", {
    get: () => st.pos / 1000,
    set: (v) => {
      if (!isFinite(v)) return;
      st.pos = Math.max(0, v * 1000);
      N.seek(Math.round(st.pos));
    },
  });
  def("duration", { get: () => (st.dur > 0 ? st.dur / 1000 : NaN) });
  def("buffered", {
    get: () => ({ length: st.buf > 0 ? 1 : 0, start: () => 0, end: () => st.buf / 1000 }),
  });
  def("playbackRate", { get: () => st.rate, set: (v) => { st.rate = Number(v) || 1; N.setRate(st.rate); } });
  def("error", { get: () => st.error });
  def("readyState", { get: () => (st.phase === "ready" ? 4 : 1) });
  video.play = () => {
    st.want = true;
    N.play();
    fire("play");
    return Promise.resolve();
  };
  video.pause = () => {
    st.want = false;
    N.pause();
    fire("pause");
  };

  root.classList.add("native");
  document.body.classList.add("native-play");

  window.__iptvNative = (raw) => {
    if (st.dead) return;
    let m;
    try { m = JSON.parse(raw); } catch { return; }
    if (m.k === "error") {
      st.error = { code: 4, message: m.name + (m.msg ? " : " + m.msg : ""), native: m };
      o.onError({ code: m.code, name: m.name, msg: m.msg });
      return;
    }
    if (m.k === "tracks") { o.onAudio?.(m.audio || []); return; }
    const prevDur = st.dur;
    st.pos = m.pos;
    st.dur = m.dur;
    st.buf = m.buf;
    st.rate = m.rate || 1;
    const phase = m.st;
    if (phase !== st.phase) {
      st.phase = phase;
      if (phase === "buffering") fire("waiting");
      else if (phase === "ready") {
        if (!st.meta) { st.meta = true; fire("durationchange"); fire("loadedmetadata"); }
        fire("canplay");
        if (m.playing) fire("playing");
      } else if (phase === "ended") fire("ended");
    } else if (phase === "ready" && m.playing && m.k === "state") fire("playing");
    if (st.dur !== prevDur && st.meta) fire("durationchange");
    if (m.k === "tick") fire("timeupdate");
  };

  N.load(o.url, o.format || "", o.ua || "", 0, o.resize || 0);

  return {
    setResize: (v) => N.setResize(v),
    selectAudio: (i) => N.selectAudio(i),
    release() {
      if (st.dead) return;
      st.dead = true;
      try { N.stop(); } catch {}
      window.__iptvNative = null;
      for (const p of ["paused", "currentTime", "duration", "buffered", "playbackRate", "error", "readyState", "play", "pause"]) delete video[p];
      root.classList.remove("native");
      document.body.classList.remove("native-play");
    },
  };
}

export { RESIZE };
