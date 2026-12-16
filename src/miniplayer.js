import Hls from "hls.js";
import mpegts from "mpegts.js";
import { api } from "./api.js";
import { h } from "./util.js";

/**
 * Aperçu vidéo miniature d'une chaîne (muet, qualité réduite, une seule connexion).
 * Il se coupe dès que le vrai lecteur s'ouvre (pour ne pas utiliser une 2e connexion du fournisseur),
 * quand l'application passe en arrière-plan ou quand son panneau n'est plus visible.
 */
export function createMini() {
  const video = h("video", { class: "mini-video", playsinline: true, preload: "auto" });
  video.muted = true;
  video.disablePictureInPicture = true;
  const msg = h("div", { class: "mini-msg" });
  const el = h("div", { class: "mini" }, video, msg);
  let hls = null, mp = null, token = 0, item = null, retry = 0;
  let wasVisible = true;

  const say = (t) => { msg.textContent = t || ""; msg.classList.toggle("hidden", !t); };
  say("");

  function destroyEngine() {
    if (hls) { try { hls.destroy(); } catch {} hls = null; }
    if (mp) { try { mp.destroy(); } catch {} mp = null; }
    video.removeAttribute("src");
    try { video.load(); } catch {}
  }

  /** Coupe le flux (la chaîne sélectionnée est gardée pour pouvoir reprendre). */
  function stop(forget = false) {
    token++;
    destroyEngine();
    if (forget) item = null;
    say("");
    el.classList.remove("live");
  }

  function fail(my, why) {
    if (my !== token) return;
    destroyEngine();
    el.classList.remove("live");
    say(why || "Aperçu indisponible");
  }

  async function play(it, format = null) {
    stop();
    item = it;
    if (!it) return;
    if (document.querySelector(".player, .guide, .gsearch")) return; // un autre écran est au premier plan
    const my = token;
    say("Chargement de l'aperçu…");
    let info;
    try {
      info = await api.resolveStream({ kind: "live", id: it.id, ext: it.ext || null, format });
    } catch {
      return fail(my);
    }
    if (my !== token) return;
    attach(info, my, it, format === null);
  }

  /** En cas d'échec : une seule nouvelle tentative avec l'autre format (HLS ↔ TS), comme le vrai lecteur. */
  function retryOther(my, it, info, canRetry) {
    if (my !== token) return; // erreur tardive d'un flux déjà remplacé
    if (!canRetry) return fail(my);
    play(it, info.format === "hls" ? "ts" : "m3u8").then(() => {});
    // `play` repart d'un jeton neuf : le résultat de cette tentative-là ne relance plus
  }

  function attach(info, my, it, canRetry) {
    const ok = () => { if (my === token) { say(""); el.classList.add("live"); } };
    video.onplaying = ok;
    video.onerror = () => retryOther(my, it, info, canRetry);
    if (info.format === "hls") {
      if (!Hls.isSupported()) { video.src = info.url; video.play().catch(() => {}); return; }
      const g = new Hls({
        enableWorker: true,
        maxBufferLength: 8,
        maxMaxBufferLength: 16,
        backBufferLength: 4,
        capLevelToPlayerSize: true,
        startLevel: 0,
        manifestLoadingMaxRetry: 1,
        levelLoadingMaxRetry: 2,
        fragLoadingMaxRetry: 2,
      });
      hls = g;
      g.on(Hls.Events.MANIFEST_PARSED, () => video.play().catch(() => {}));
      g.on(Hls.Events.ERROR, (_e, d) => {
        if (!d.fatal || my !== token) return;
        if (d.type === Hls.ErrorTypes.MEDIA_ERROR && (retry = retry + 1) < 3) g.recoverMediaError();
        else retryOther(my, it, info, canRetry);
      });
      retry = 0;
      g.loadSource(info.url);
      g.attachMedia(video);
    } else if (info.format === "ts") {
      if (!mpegts.getFeatureList().mseLivePlayback) return fail(my, "Aperçu non pris en charge ici");
      const p = mpegts.createPlayer(
        { type: "mpegts", isLive: true, url: info.url },
        { enableWorker: true, enableStashBuffer: true, stashInitialSize: 384 * 1024, liveBufferLatencyChasing: true, liveBufferLatencyMaxLatency: 25, liveBufferLatencyMinRemain: 12 }
      );
      mp = p;
      p.on(mpegts.Events.ERROR, () => retryOther(my, it, info, canRetry));
      p.attachMediaElement(video);
      p.load();
      p.play()?.catch?.(() => {});
    } else {
      video.src = info.url;
      video.play().catch(() => {});
    }
  }

  // un vrai lecteur s'ouvre : on libère la connexion ; il se ferme : on reprend l'aperçu de la chaîne sélectionnée
  let resumeTimer = 0;
  const onOpen = () => { clearTimeout(resumeTimer); stop(); };
  const onClose = () => {
    clearTimeout(resumeTimer);
    resumeTimer = setTimeout(() => { if (item && el.isConnected && visible() && !document.querySelector(".player")) play(item); }, 700);
  };
  const visible = () => el.offsetParent !== null && document.visibilityState === "visible";
  const onVis = () => { if (document.visibilityState !== "visible") stop(); };
  window.addEventListener("player-open", onOpen);
  window.addEventListener("player-close", onClose);
  document.addEventListener("visibilitychange", onVis);

  // le panneau n'est plus affiché (autre onglet) : on coupe ; il revient : on reprend
  const io = new IntersectionObserver((entries) => {
    const now = entries[entries.length - 1].isIntersecting;
    if (now === wasVisible) return;
    wasVisible = now;
    if (!now) stop();
    else if (item) play(item);
  });
  io.observe(el);

  return {
    el,
    play,
    stop,
    /** Chaîne actuellement sélectionnée (ou null). */
    get item() { return item; },
    destroy() {
      stop(true);
      io.disconnect();
      clearTimeout(resumeTimer);
      window.removeEventListener("player-open", onOpen);
      window.removeEventListener("player-close", onClose);
      document.removeEventListener("visibilitychange", onVis);
    },
  };
}
