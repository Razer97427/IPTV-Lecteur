import Hls from "hls.js";
import { nativeAvailable, attachNativeEngine } from "./nativeplayer.js";
import mpegts from "mpegts.js";
import { api } from "./api.js";
import { h, icon, fmtTime, fmtClock, fmtDay, toast, errMsg } from "./util.js";
import { openLayer, sheet } from "./nav.js";

let current = null; // un seul lecteur à la fois

/**
 * Ouvre le lecteur plein écran.
 * @param {object} o
 *  kind: 'live' | 'vod' | 'episode' | 'series' | 'local'
 *  id, title, subtitle, logo, ext, seriesId
 *  ctx: {kind,cat,query,sort,index,total}  → zapping des chaînes
 *  localId: id d'un téléchargement terminé
 *  localExt: extension du fichier local
 */
export async function openPlayer(o) {
  window.dispatchEvent(new Event("player-open")); // les aperçus vidéo libèrent leur connexion
  if (current) current.destroy();
  const isLive = o.kind === "live" && !o.catchup; // un replay (rattrapage) se comporte comme un film
  let cfg = {
    auto_next: true,
    auto_reconnect: true,
    buffer_mode: "normal",
    hls_engine: "auto",
    reconnect_retries: 8,
    stall_timeout_sec: 15,
    auto_fallback_format: true,
    show_stream_stats: false,
  };
  const BUFFER_PROFILES = {
    low: {
      hlsMax: 16, hlsMaxMax: 32, hlsBack: 10, hlsLiveSync: 2, hlsLiveMax: 6,
      tsStash: 256 * 1024, tsChase: true, tsMaxLat: 15, tsMinRem: 5, cushion: 1.0,
    },
    normal: {
      hlsMax: 40, hlsMaxMax: 75, hlsBack: 20, hlsLiveSync: 3, hlsLiveMax: 9,
      tsStash: 512 * 1024, tsChase: true, tsMaxLat: 28, tsMinRem: 14, cushion: 2.5,
    },
    high: {
      hlsMax: 70, hlsMaxMax: 120, hlsBack: 30, hlsLiveSync: 4, hlsLiveMax: 13,
      tsStash: 1024 * 1024, tsChase: true, tsMaxLat: 48, tsMinRem: 24, cushion: 4.5,
    },
    max: {
      hlsMax: 110, hlsMaxMax: 180, hlsBack: 30, hlsLiveSync: 5, hlsLiveMax: 18,
      tsStash: 2048 * 1024, tsChase: false, tsMaxLat: 75, tsMinRem: 35, cushion: 7.0,
    },
  };
  const getBufProfile = () => BUFFER_PROFILES[cfg.buffer_mode] || BUFFER_PROFILES.normal;

  const state = {
    o: { ...o },
    fmtOverride: null,
    hlsEngineOverride: null,
    engineName: "",
    triedAlt: false,
    hls: null,
    mp: null,
    saveTimer: 0,
    epgTimer: 0,
    uiTimer: 0,
    sleepTimer: 0,
    statsTimer: 0,
    cushionTimer: 0,
    stallCount: 0,
    checkingStream: false,
    wake: null,
    seeking: false,
    aspect: 0,
    recording: null,
    retry: 0,
    retryTimer: 0,
    okTimer: 0,
    wd: 0,
    lastT: -1,
    lastChange: Date.now(),
    epIndex: typeof o.epIndex === "number" ? o.epIndex : -1,
    num: "",
    numTimer: 0,
    subCues: [],
    subDelay: 0,
    subTrack: null,
    nextTimer: 0,
  };
  const eps = o.kind === "episode" && Array.isArray(o.episodes) && o.episodes.length > 1 ? o.episodes : null;

  // ---------------------------------------------------------------- DOM
  const video = h("video", { playsinline: true, "webkit-playsinline": true, preload: "auto" });
  video.autoplay = true;
  const canNativeHls = Boolean(video.canPlayType("application/vnd.apple.mpegurl") || video.canPlayType("audio/mpegurl"));
  const statsEl = h("div", { class: "p-stats hidden" });
  const titleEl = h("div", { class: "p-title" });
  const subEl = h("div", { class: "p-sub" });
  const epgBar = h("div", { class: "p-epgbar" }, h("i"));
  const spinner = h("div", { class: "p-spinner" }, h("div", { class: "spin" }));
  const errBox = h("div", { class: "p-error hidden" });
  const seek = h("input", { type: "range", min: "0", max: "1000", value: "0", class: "p-seek" });
  const timeEl = h("span", { class: "p-time" }, "0:00");
  const durEl = h("span", { class: "p-time" }, "0:00");
  const playBtn = h("button", { class: "p-big", onClick: () => togglePlay() }, icon("pause", 34));
  const toast2 = h("div", { class: "p-flash hidden" });

  const btn = (name, fn, size = 24, cls = "") => h("button", { class: "p-btn " + cls, onClick: (e) => { e.stopPropagation(); fn(); } }, icon(name, size));

  const prevBtn = isLive ? btn("prev", () => zap(-1), 28) : btn("rew", () => skip(-10), 30);
  const nextBtn = isLive ? btn("next", () => zap(1), 28) : btn("fwd", () => skip(10), 30);
  const recBtn = isLive ? btn("rec", () => toggleRecord(), 22, "rec") : null;
  const chip = (label, fn, ic) => h("button", { class: "p-chip", onClick: (e) => { e.stopPropagation(); fn(); } }, ic ? icon(ic, 16) : null, label);
  const epChips = eps
    ? [chip("Épisode précédent", () => playEpisode(state.epIndex - 1), "prev"), chip("Épisode suivant", () => playEpisode(state.epIndex + 1), "next"), chip("Épisodes", () => openEpisodes(), "list")]
    : [];
  const liveChips = isLive && !o.localId ? [chip("Programmes", () => openEpg(), "list")] : [];
  const numBox = h("div", { class: "p-num hidden" });
  const nextCard = h("div", { class: "p-next hidden" });

  const root = h(
    "div",
    { class: "player ui" },
    video,
    h("div", { class: "p-zone left" }),
    h("div", { class: "p-zone right" }),
    spinner,
    errBox,
    toast2,
    numBox,
    nextCard,
    h(
      "div",
      { class: "p-top" },
      btn("back", () => close(), 26),
      h("div", { class: "p-titles" }, titleEl, subEl, isLive ? epgBar : null),
      recBtn,
      btn("more", () => openMenu(), 24)
    ),
    h("div", { class: "p-center" }, prevBtn, playBtn, nextBtn),
    h(
      "div",
      { class: "p-bottom" },
      isLive
        ? h("div", { class: "row" }, h("div", { class: "p-livebadge" }, h("i"), "EN DIRECT"), statsEl)
        : h("div", { class: "p-seekrow" }, timeEl, seek, durEl, statsEl),
      h("div", { class: "p-actions" }, epChips, liveChips, btn("full", () => toggleFullscreen(), 22))
    )
  );
  document.body.append(root);
  titleEl.textContent = o.title || "";
  subEl.textContent = o.catchup ? `Replay · ${fmtClock(o.catchup.start)}–${fmtClock(o.catchup.end)}` : o.subtitle || "";

  // ---------------------------------------------------------------- UI helpers
  const showUi = () => {
    const wasHidden = !root.classList.contains("ui");
    root.classList.add("ui");
    // à la télécommande : le focus va sur le bouton lecture dès que l'interface apparaît
    if (wasHidden && document.body.classList.contains("kbd")) setTimeout(() => playBtn.focus({ preventScroll: true }), 30);
    clearTimeout(state.uiTimer);
    state.uiTimer = setTimeout(() => {
      if (!video.paused && !document.querySelector(".sheet-back")) {
        root.classList.remove("ui");
        if (root.contains(document.activeElement)) document.activeElement.blur();
      }
    }, 4200);
  };
  const flash = (txt) => {
    toast2.textContent = txt;
    toast2.classList.remove("hidden");
    clearTimeout(flash.t);
    flash.t = setTimeout(() => toast2.classList.add("hidden"), 900);
  };
  const togglePlay = () => {
    if (video.paused) video.play().catch(() => {});
    else video.pause();
    showUi();
  };
  const skip = (d) => {
    if (!isFinite(video.duration)) return;
    video.currentTime = Math.max(0, Math.min(video.duration, video.currentTime + d));
    flash((d > 0 ? "+" : "") + d + " s");
    showUi();
  };
  const toggleFullscreen = async () => {
    try {
      if (document.fullscreenElement) {
        await document.exitFullscreen();
        screen.orientation?.unlock?.();
      } else {
        await root.requestFullscreen();
        await screen.orientation?.lock?.("landscape").catch(() => {});
      }
    } catch {
      toast("Plein écran indisponible");
    }
  };

  // tap simple = afficher/masquer ; double tap sur les côtés = ±10 s
  let lastTap = 0;
  root.addEventListener("click", (e) => {
    if (e.target.closest("button, input, .p-top, .p-bottom, .p-center, .sheet-back")) return;
    const now = Date.now();
    const side = e.target.closest(".p-zone");
    if (now - lastTap < 320 && side && !isLive) {
      skip(side.classList.contains("left") ? -10 : 10);
      lastTap = 0;
      return;
    }
    lastTap = now;
    if (root.classList.contains("ui") && !video.paused) root.classList.remove("ui");
    else showUi();
  });
  root.addEventListener("mousemove", showUi);

  const onKey = (e) => {
    if (state.dead || document.querySelector(".sheet-back")) return;
    const k = e.key;
    const hidden = !root.classList.contains("ui");
    const handled = () => e.preventDefault();
    // numéro de chaîne tapé au clavier / à la télécommande
    if (isLive && /^[0-9]$/.test(k)) { handled(); return typeNum(k); }
    if (isLive && k === "Enter" && state.num) { handled(); return commitNum(); }
    // panneau « programmes » ouvert : ← → parcourent les programmes, ↑ ↓ changent de chaîne
    if (isLive && ep.open) {
      bumpEpg();
      if (k === "ArrowLeft") { handled(); ep.sel = Math.max(0, ep.sel - 1); return drawEpg(); }
      if (k === "ArrowRight") { handled(); ep.sel = Math.min(ep.list.length - 1, ep.sel + 1); return drawEpg(); }
      if (k === "ArrowUp" || k === "PageUp") { handled(); return zap(-1); }
      if (k === "ArrowDown" || k === "PageDown") { handled(); return zap(1); }
      if (k === "Enter" || k === " ") { handled(); return epgActivate(); }
      if (k === "Escape" || k === "Backspace" || k === "i" || k === "Info" || k === "GoBack") { handled(); return closeEpg(); }
    }
    // touches de chaîne, quelle que soit l'interface affichée
    if (isLive && (k === "ChannelUp" || k === "PageDown")) { handled(); return zap(1); }
    if (isLive && (k === "ChannelDown" || k === "PageUp")) { handled(); return zap(-1); }
    if (isLive && !state.o.localId && (k === "i" || k === "Info" || k === "Guide")) { handled(); return openEpg(); }
    // touches média (télécommandes, claviers)
    if (k === "MediaPlayPause") { handled(); return togglePlay(); }
    if (k === "MediaPlay") { handled(); return video.play().catch(() => {}); }
    if (k === "MediaPause") { handled(); return video.pause(); }
    if (k === "MediaTrackNext") { handled(); return isLive ? zap(1) : skip(30); }
    if (k === "MediaTrackPrevious") { handled(); return isLive ? zap(-1) : skip(-30); }
    if (k === "MediaFastForward") { handled(); return skip(30); }
    if (k === "MediaRewind") { handled(); return skip(-30); }
    if (k === "f") return toggleFullscreen();
    if (k === "Escape" && !document.fullscreenElement) return close();
    if (!hidden) { showUi(); if (k === " " && e.target === document.body) { handled(); togglePlay(); } return; }
    // interface masquée : les flèches pilotent directement la lecture
    if (k === "Enter" || k === " " || k === "k") { handled(); togglePlay(); showUi(); }
    else if (k === "ArrowLeft") { handled(); isLive ? (state.o.localId ? showUi() : openEpg()) : skip(-10); }
    else if (k === "ArrowRight") { handled(); isLive ? (state.o.localId ? showUi() : openEpg()) : skip(10); }
    else if (k === "ArrowDown") { handled(); isLive ? zap(1) : showUi(); }
    else if (k === "ArrowUp") { handled(); isLive ? zap(-1) : showUi(); }
  };
  document.addEventListener("keydown", onKey);

  // seek
  seek.addEventListener("input", () => {
    state.seeking = true;
    if (isFinite(video.duration)) timeEl.textContent = fmtTime((seek.value / 1000) * video.duration);
    showUi();
  });
  seek.addEventListener("change", () => {
    if (isFinite(video.duration)) video.currentTime = (seek.value / 1000) * video.duration;
    state.seeking = false;
  });

  // état vidéo
  video.addEventListener("play", () => playBtn.replaceChildren(icon("pause", 34)));
  video.addEventListener("pause", () => { playBtn.replaceChildren(icon("play", 34)); root.classList.add("ui"); });
  function bufferedAhead() {
    try {
      const t = video.currentTime;
      const b = video.buffered;
      for (let i = 0; i < b.length; i++) {
        if (b.start(i) <= t + 0.5 && b.end(i) >= t) return Math.max(0, b.end(i) - t);
      }
    } catch {}
    return 0;
  }

  function updateStatsPill() {
    if (!cfg.show_stream_stats || state.dead) {
      statsEl.classList.add("hidden");
      return;
    }
    const ahead = bufferedAhead();
    const cls = ahead >= 6 ? "ok" : ahead >= 2 ? "warn" : "bad";
    const retryTxt = state.retry > 0 ? ` · ↻${state.retry}` : "";
    statsEl.className = "p-stats " + cls;
    statsEl.replaceChildren(
      h("i"),
      `Tampon ${ahead.toFixed(1)} s${state.engineName ? " · " + state.engineName : ""}${retryTxt}`
    );
  }

  video.addEventListener("waiting", () => {
    spinner.classList.add("on");
    clearTimeout(state.okTimer);
    if (state.seeking || state.dead || state.checkingStream) return;
    state.stallCount++;
    const cushion = getBufProfile().cushion;
    // Si le flux micro-coupe plusieurs fois, on attend de reconstituer une réserve de tampon avant de relancer
    if (state.stallCount >= 2 && cushion >= 2.0 && !state.cushionTimer) {
      const t0 = Date.now();
      state.cushionTimer = setInterval(() => {
        if (state.dead || video.paused === false && bufferedAhead() >= cushion || Date.now() - t0 > 6500) {
          clearInterval(state.cushionTimer);
          state.cushionTimer = 0;
          if (!state.dead && video.paused) video.play().catch(() => {});
        }
      }, 250);
    }
  });
  video.addEventListener("playing", () => {
    spinner.classList.remove("on");
    errBox.classList.add("hidden");
    showUi();
    // une lecture stable pendant 15 s remet les compteurs de reconnexions et de micro-coupures à zéro
    clearTimeout(state.okTimer);
    state.okTimer = setTimeout(() => { state.retry = 0; state.stallCount = 0; }, 15000);
  });
  video.addEventListener("canplay", () => spinner.classList.remove("on"));
  video.addEventListener("timeupdate", () => {
    if (isLive || state.seeking) return;
    timeEl.textContent = fmtTime(video.currentTime);
    if (isFinite(video.duration) && video.duration > 0) seek.value = String((video.currentTime / video.duration) * 1000);
  });
  video.addEventListener("durationchange", () => {
    if (!isLive && isFinite(video.duration)) durEl.textContent = fmtTime(video.duration);
  });
  video.addEventListener("loadedmetadata", () => {
    const s = state.o.startAt;
    if (!isLive && s > 5 && isFinite(video.duration) && s < video.duration - 15) video.currentTime = s;
    state.o.startAt = 0;
  });
  video.addEventListener("ended", () => {
    if (isLive) return;
    saveProgress(true);
    if (eps && cfg.auto_next && state.epIndex + 1 < eps.length) return showNextUp();
    close();
  });
  video.addEventListener("error", () => {
    if (state.dead || state.checkingStream || video.error?.code === 1) return;
    // Pour les flux gérés par hls.js/mpegts.js, les erreurs fatales passent par leurs propres handlers.
    if (!state.hls && !state.mp && video.getAttribute("src")) {
      // format non pris en charge = définitif : inutile de réessayer
      if (video.error?.code === 4 || !reconnect()) fallbackOrFail(mediaErrorText(video.error));
    }
  });

  /** Reconnexion automatique (paramétrable, ou continue si reconnect_retries === 0) quand le flux coupe. */
  function reconnect() {
    if (state.dead || state.checkingStream || !cfg.auto_reconnect || state.o.localId) return false;
    const maxRetries = cfg.reconnect_retries === 0 ? 9999 : (Number(cfg.reconnect_retries) || 8);
    if (state.retry >= maxRetries) return false;
    state.retry++;
    // Après 3 échecs d'affilée sur un format en direct, essaie l'autre format (HLS <-> TS) si autorisé
    if (isLive && cfg.auto_fallback_format !== false && !state.triedAlt && state.retry === 3) {
      state.triedAlt = true;
      state.fmtOverride = state.info?.format === "hls" ? "ts" : "m3u8";
      flash("Bascule de secours (" + (state.fmtOverride === "ts" ? "MPEG-TS" : "HLS") + ")…");
      clearTimeout(state.retryTimer);
      state.retryTimer = setTimeout(() => { if (!state.dead) start(); }, 900);
      return true;
    }
    const wait = Math.min(8000, 1100 * Math.min(state.retry, 7));
    const maxLabel = cfg.reconnect_retries === 0 ? "∞" : maxRetries;
    spinner.classList.add("on");
    flash(`Reconnexion… (${state.retry}/${maxLabel})`);
    if (!isLive && isFinite(video.currentTime) && video.currentTime > 3) state.o.startAt = video.currentTime;
    clearTimeout(state.retryTimer);
    state.retryTimer = setTimeout(() => { if (!state.dead) start(); }, wait);
    return true;
  }
  // flux figé (ni image ni erreur) : on relance selon le délai configuré
  state.wd = setInterval(() => {
    if (state.dead || state.checkingStream || state.o.localId) return;
    if (video.paused || state.seeking) { state.lastChange = Date.now(); return; }
    if (video.currentTime !== state.lastT) { state.lastT = video.currentTime; state.lastChange = Date.now(); return; }
    const stallMs = Math.max(8, Number(cfg.stall_timeout_sec) || 15) * 1000;
    if (Date.now() - state.lastChange > stallMs) {
      state.lastChange = Date.now();
      reconnect();
    }
  }, 3000);
  state.statsTimer = setInterval(updateStatsPill, 1000);

  // ---------------------------------------------------------------- source
  function destroyEngine() {
    if (state.hls) { try { state.hls.destroy(); } catch {} state.hls = null; }
    if (state.mp) { try { state.mp.destroy(); } catch {} state.mp = null; }
    if (state.native) { state.native.release(); state.native = null; state.nativeAudio = []; }
    clearTimeout(state.silentTimer);
    video.removeAttribute("src");
    video.load();
  }

  function fail(msg) {
    spinner.classList.remove("on");
    errBox.classList.remove("hidden");
    root.classList.add("ui");
    errBox.replaceChildren(
      h("div", { class: "p-error-title" }, "Lecture impossible"),
      h("div", { class: "p-error-msg" }, msg),
      h("div", { class: "row" },
        h("button", { class: "btn", onClick: () => { state.triedAlt = false; state.fmtOverride = null; start(); } }, "Réessayer"),
        state.info?.direct
          ? h("button", { class: "btn ghost", onClick: () => { navigator.clipboard?.writeText(state.info.direct).then(() => toast("Lien copié")).catch(() => toast("Copie impossible")); } }, "Copier le lien")
          : null
      )
    );
  }

  function mediaErrorText(e) {
    if (!e) return "Erreur inconnue";
    return ({ 1: "Lecture annulée", 2: "Erreur réseau", 3: "Flux illisible (codec non pris en charge ?)", 4: "Format non pris en charge par ce lecteur" })[e.code] || e.message || "Erreur de lecture";
  }

  // Bascule HLS <-> TS une fois pour les flux live en cas d'échec.
  function fallbackOrFail(msg) {
    if (isLive && cfg.auto_fallback_format !== false && !state.triedAlt && state.o.kind === "live" && !state.o.localId) {
      state.triedAlt = true;
      state.fmtOverride = state.info?.format === "hls" ? "ts" : "m3u8";
      flash("Nouvelle tentative (" + (state.fmtOverride === "ts" ? "TS" : "HLS") + ")");
      start();
    } else fail(msg);
  }

  async function start() {
    if (state.dead) return;
    spinner.classList.add("on");
    errBox.classList.add("hidden");
    destroyEngine();
    let info;
    try {
      if (state.o.localId) {
        const url = await api.downloadPlayUrl(state.o.localId);
        info = { url, direct: "", format: (state.o.localExt || "").toLowerCase() === "ts" ? "tsfile" : "file" };
      } else if (state.o.catchup) {
        info = await api.resolveCatchup(state.o.id, state.o.catchup.start, state.o.catchup.end);
      } else {
        info = await api.resolveStream({ kind: state.o.kind, id: state.o.id, ext: state.o.ext || null, format: state.fmtOverride });
      }
    } catch (e) {
      if (!state.dead) fail(errMsg(e));
      return;
    }
    if (state.dead) return;
    state.info = info;
    state.lastChange = Date.now();
    state.lastT = -1;
    if (isLive && !state.o.localId && state.recentFor !== state.o.id) {
      state.recentFor = state.o.id;
      api.touchRecent(state.o.id).catch(() => {});
    }
    attach(info);
  }

  /** Lecteur Android natif (ExoPlayer) : décodeurs matériels de l'appareil (Dolby AC-3 / E-AC-3, MP2, HEVC…). */
  function attachExo(info) {
    destroyEngine();
    state.engineName = "Lecteur Android";
    state.native = attachNativeEngine(video, root, {
      url: info.url,
      format: info.format,
      ua: cfg.user_agent || "",
      resize: state.aspect,
      onAudio: (list) => {
        state.nativeAudio = list;
        const sel = list.find((t) => t.sel);
        state.engineName = "Lecteur Android" + (sel?.codec ? " · " + sel.codec : "");
        updateStatsPill();
      },
      onError: (e) => {
        if (state.dead) return;
        state.nativeFailed = true;
        const be = cfg.player_backend || "auto";
        if (be !== "android") {
          flash("Lecteur Android en échec → navigateur");
          return attach(info);
        }
        if (!reconnect()) fail("Lecteur Android : " + (e.name || "erreur") + (e.msg ? " (" + e.msg + ")" : ""));
      },
    });
    updateStatsPill();
    showUi();
  }

  /** Bascule sur le lecteur Android quand le navigateur ne sait pas lire le son / le flux. Renvoie true si fait. */
  function tryExo(info, why) {
    if (state.nativeFailed || (cfg.player_backend || "auto") === "webview" || !nativeAvailable()) return false;
    flash(why + " → lecteur Android");
    attachExo(info);
    return true;
  }

  function attachNativeHls(info) {
    destroyEngine();
    state.engineName = "HLS natif";
    video.src = info.url;
    video.play().catch(() => {});
    updateStatsPill();
  }

  function attach(info) {
    const prof = getBufProfile();
    state.retries = 0;
    state.mediaRetries = 0;

    const be = cfg.player_backend || "auto";
    if (be === "android" && nativeAvailable()) return attachExo(info);
    // navigateur : si l'image tourne mais qu'aucun son n'est décodé (Dolby…), on passe au lecteur Android
    if (be === "auto" && nativeAvailable() && !state.nativeFailed) {
      clearTimeout(state.silentTimer);
      state.silentTimer = setTimeout(() => {
        if (state.dead || state.native || video.paused || video.muted || video.currentTime < 1) return;
        if (video.webkitAudioDecodedByteCount === 0) tryExo(info, "Son non décodé");
      }, 6000);
    }

    if (info.format === "hls") {
      const eng = state.hlsEngineOverride || cfg.hls_engine || "auto";
      const useNativeDirect = (eng === "native" && canNativeHls) || !Hls.isSupported();
      if (useNativeDirect) {
        attachNativeHls(info);
      } else {
        state.engineName = "HLS";
        let hasVideoCodec = false;
        let hasAudioCodec = false;
        let checkedSilentAudio = false;
        const hls = new Hls({
          enableWorker: true,
          maxBufferLength: prof.hlsMax,
          maxMaxBufferLength: prof.hlsMaxMax,
          backBufferLength: prof.hlsBack,
          liveSyncDurationCount: prof.hlsLiveSync,
          liveMaxLatencyDurationCount: prof.hlsLiveMax,
          maxBufferHole: 0.8,
          highBufferWatchdogPeriod: 3,
          nudgeMaxRetry: 6,
          manifestLoadingTimeOut: 15000,
          manifestLoadingMaxRetry: 4,
          levelLoadingTimeOut: 15000,
          levelLoadingMaxRetry: 4,
          fragLoadingTimeOut: 25000,
          fragLoadingMaxRetry: 6,
          startFragPrefetch: true,
        });
        state.hls = hls;
        hls.on(Hls.Events.MANIFEST_PARSED, () => video.play().catch(() => {}));
        hls.on(Hls.Events.BUFFER_CODECS, (_e, data) => {
          if (data?.video) hasVideoCodec = true;
          if (data?.audio) hasAudioCodec = true;
        });
        hls.on(Hls.Events.FRAG_BUFFERED, () => {
          if (checkedSilentAudio || eng !== "auto") return;
          checkedSilentAudio = true;
          // Piste audio absente du remux MSE (ex. Dolby Digital Plus E-AC-3 ignoré par hls.js)
          if (hasVideoCodec && !hasAudioCodec && (!hls.audioTracks || hls.audioTracks.length === 0)) {
            if (tryExo(info, "Audio Dolby")) return;
            if (canNativeHls) {
              flash("Audio Dolby détecté → HLS natif");
              attachNativeHls(info);
            } else if (isLive && cfg.auto_fallback_format !== false && !state.triedAlt) {
              state.triedAlt = true;
              state.fmtOverride = "ts";
              flash("Audio non décodé en HLS → MPEG-TS");
              start();
            }
          }
        });
        hls.on(Hls.Events.ERROR, (_e, d) => {
          const reason = String(d?.reason || d?.error?.message || "");
          // hls.js rejette E-AC-3 (0x87) avec une erreur non fatale FRAG_PARSING_ERROR : on bascule immédiatement !
          if (!d.fatal && eng === "auto" && /Unsupported EC-3|Containerless ec-3/i.test(reason)) {
            if (tryExo(info, "Audio Dolby E-AC-3")) return;
            if (canNativeHls) {
              flash("Audio Dolby E-AC-3 → HLS natif");
              return attachNativeHls(info);
            }
            if (isLive && cfg.auto_fallback_format !== false && !state.triedAlt) {
              state.triedAlt = true;
              state.fmtOverride = "ts";
              flash("Audio Dolby E-AC-3 → MPEG-TS");
              return start();
            }
          }
          if (!d.fatal) return;
          if (d.type === Hls.ErrorTypes.MEDIA_ERROR && tryExo(info, "Erreur de lecture")) return;
          if (d.type === Hls.ErrorTypes.NETWORK_ERROR && (state.retries = (state.retries || 0) + 1) < 4) hls.startLoad();
          else if (d.type === Hls.ErrorTypes.MEDIA_ERROR && (state.mediaRetries = (state.mediaRetries || 0) + 1) < 3) hls.recoverMediaError();
          else if (eng === "auto" && canNativeHls && state.engineName !== "HLS natif") {
            flash("Repli sur HLS natif…");
            attachNativeHls(info);
          } else if (!reconnect()) fallbackOrFail("Flux HLS inaccessible (" + (d.details || d.type) + ")");
        });
        hls.loadSource(info.url);
        hls.attachMedia(video);
      }
    } else if (info.format === "ts" || info.format === "tsfile") {
      if (!mpegts.getFeatureList().mseLivePlayback) return fail("Ce système ne sait pas lire les flux TS");
      state.engineName = "MPEG-TS";
      const live = info.format === "ts";
      const mp = mpegts.createPlayer(
        { type: "mpegts", isLive: live, url: info.url },
        {
          enableWorker: true,
          // Tampon d'entrée activé même en direct pour absorber les serveurs envoyant des rafales de 10 s
          enableStashBuffer: true,
          stashInitialSize: live ? prof.tsStash : 1024 * 1024,
          liveBufferLatencyChasing: live && prof.tsChase,
          liveBufferLatencyMaxLatency: prof.tsMaxLat,
          liveBufferLatencyMinRemain: prof.tsMinRem,
          autoCleanupSourceBuffer: true,
          autoCleanupMaxBackwardDuration: 30,
          autoCleanupMinBackwardDuration: 15,
          lazyLoad: !live,
        }
      );
      state.mp = mp;
      mp.on(mpegts.Events.ERROR, (type, detail) => { if (type === mpegts.ErrorTypes.MEDIA_ERROR && tryExo(info, "Erreur de lecture")) return; if (!reconnect()) fallbackOrFail("Flux TS inaccessible (" + (detail || type) + ")"); });
      mp.attachMediaElement(video);
      mp.load();
      mp.play()?.catch?.(() => {});
    } else {
      state.engineName = "Direct";
      video.src = info.url;
      video.play().catch(() => {});
    }
    updateStatsPill();
    showUi();
  }

  // ---------------------------------------------------------------- zapping & EPG
  async function zap(dir) {
    const c = state.o.ctx;
    if (!c) return;
    const idx = c.index + dir;
    if (idx < 0 || idx >= c.total) return;
    try {
      const page = await api.getItems({ kind: c.kind, cat: c.cat, query: c.query, sort: c.sort, offset: idx, limit: 1 });
      const it = page.items[0];
      if (!it) return;
      c.index = idx;
      switchLive(it, c);
    } catch (e) {
      toast(errMsg(e));
    }
  }

  function switchLive(it, ctx) {
    state.o = { ...state.o, id: it.id, title: it.name, logo: it.logo, ext: it.ext, archive: it.archive, ctx };
    state.triedAlt = false;
    state.fmtOverride = null;
    state.hlsEngineOverride = null;
    state.nativeFailed = false;
    state.retry = 0;
    state.stallCount = 0;
    titleEl.textContent = it.name;
    if (ep.open) { ep.list = []; ep.sel = 0; drawEpg(); loadEpgPanel(); bumpEpg(); }
    subEl.textContent = "";
    epgBar.firstChild.style.width = "0%";
    flash(it.name);
    start();
    loadEpg();
  }

  function typeNum(d) {
    if (state.num.length >= 5) return;
    state.num += d;
    numBox.textContent = state.num;
    numBox.classList.remove("hidden");
    clearTimeout(state.numTimer);
    state.numTimer = setTimeout(commitNum, 1600);
  }
  async function commitNum() {
    clearTimeout(state.numTimer);
    const n = parseInt(state.num, 10);
    state.num = "";
    numBox.classList.add("hidden");
    if (!n && n !== 0) return;
    try {
      const r = await api.locateLive(n);
      if (!r) return flash("Chaîne " + n + " introuvable");
      const total = (await api.getItems({ kind: "live", cat: "all", limit: 1 })).total;
      switchLive(r.item, { kind: "live", cat: "all", query: "", sort: null, index: r.index, total });
    } catch (e) {
      toast(errMsg(e));
    }
  }

  // ---------------------------------------------------------------- programmes de la chaîne (← →)
  const ep = { open: false, closing: false, list: [], sel: 0, layer: null, timer: 0, token: 0, kicked: false };
  const epHead = h("div", { class: "pe-head" });
  const epTrack = h("div", { class: "pe-track" });
  const epMeta = h("div", { class: "pe-meta" });
  const epDesc = h("div", { class: "pe-desc" });
  const epAct = h("button", { class: "btn pe-act hidden", onClick: (e) => { e.stopPropagation(); epgActivate(); } });
  const epPanel = h("div", { class: "p-epgpanel hidden", onClick: (e) => e.stopPropagation() },
    h("button", { class: "pe-close", title: "Fermer", onClick: (e) => { e.stopPropagation(); closeEpg(); } }, icon("close", 18)),
    epHead, epTrack, epMeta, epDesc,
    h("div", { class: "pe-foot" }, epAct, h("div", { class: "pe-keys" }, "← → programmes · ↑ ↓ chaîne · Échap fermer")));
  root.append(epPanel);

  /** Laisse le panneau ouvert 12 s après la dernière touche. */
  function bumpEpg() {
    clearTimeout(ep.timer);
    ep.timer = setTimeout(closeEpg, 12000);
  }

  function openEpg() {
    if (!isLive || state.o.localId || ep.open || state.dead) return;
    ep.open = true;
    ep.closing = false;
    // le panneau est un calque : Retour (Android) le ferme avant de quitter le lecteur
    ep.layer = openLayer(() => {
      ep.open = false;
      ep.closing = false;
      ep.layer = null;
      clearTimeout(ep.timer);
      epPanel.classList.add("hidden");
      root.classList.remove("epg-open");
    });
    root.classList.add("epg-open");
    root.classList.remove("ui");
    if (root.contains(document.activeElement)) document.activeElement.blur();
    epPanel.classList.remove("hidden");
    ep.list = [];
    ep.sel = 0;
    drawEpg();
    loadEpgPanel();
    bumpEpg();
    // guide complet pas encore chargé (lancement récent, jamais ouvert) : on le charge puis on redessine
    if (!ep.kicked) {
      ep.kicked = true;
      api.epgStatus().then((s) => { if (!s.loaded) api.loadEpg(false).then(() => ep.open && loadEpgPanel()).catch(() => {}); }).catch(() => {});
    }
  }

  function closeEpg() {
    if (!ep.open || ep.closing || !ep.layer) return;
    ep.closing = true;
    ep.layer.close();
  }

  async function loadEpgPanel() {
    const id = state.o.id, tok = ++ep.token;
    const now = Date.now() / 1000;
    const past = state.o.archive > 0 ? Math.min(state.o.archive, 7) * 86400 : 3 * 3600;
    let list = [];
    try {
      const g = await api.getGuide([id], now - past, now + 36 * 3600);
      list = (g[id] || []).slice().sort((a, b) => a.start - b.start);
    } catch {}
    if (tok !== ep.token || !ep.open) return;
    ep.list = list;
    let i = list.findIndex((p) => p.start <= now && p.end > now);
    if (i < 0) i = list.findIndex((p) => p.start > now);
    ep.sel = Math.max(0, i);
    drawEpg(true);
  }

  /** Ce que fait « OK » sur le programme choisi (null : rien). */
  function epgAction(p) {
    const now = Date.now() / 1000;
    const name = state.o.title || "";
    if (p.start <= now && p.end > now) return { label: "Retour au direct", run: () => closeEpg() };
    if (p.end <= now) {
      if (state.o.archive === 0) return null;
      return {
        label: "Revoir (replay)",
        run: () => {
          const o2 = { kind: "live", id: state.o.id, title: `${p.title} — ${name}`, logo: state.o.logo, catchup: { start: p.start, end: p.end } };
          closeEpg();
          close();
          setTimeout(() => openPlayer(o2), 350); // le temps que l'ancien lecteur soit refermé
        },
      };
    }
    return {
      label: `Me rappeler à ${fmtClock(p.start)}`,
      run: async () => {
        try {
          await api.addReminder({ chanId: state.o.id, chanName: name, logo: state.o.logo, title: p.title, start: p.start });
          flash(`Rappel à ${fmtClock(p.start)}`);
        } catch (e) { toast(errMsg(e), 4000); }
      },
    };
  }
  function epgActivate() {
    const p = ep.list[ep.sel];
    const a = p && epgAction(p);
    if (a) a.run();
  }

  function drawEpg(scroll = false) {
    const now = Date.now() / 1000;
    const pos = state.o.ctx && state.o.ctx.total ? ` · ${state.o.ctx.index + 1}/${state.o.ctx.total}` : "";
    epHead.textContent = (state.o.title || "") + pos;
    epTrack.replaceChildren(...ep.list.map((p, i) =>
      h("div", {
        class: "pe-card" + (i === ep.sel ? " sel" : "") + (p.end <= now ? " past" : p.start <= now ? " now" : ""),
        onClick: (e) => { e.stopPropagation(); ep.sel = i; bumpEpg(); drawEpg(); },
      }, h("div", { class: "pe-time" }, `${fmtClock(p.start)} – ${fmtClock(p.end)}`), h("div", { class: "pe-title" }, p.title || "—"))));
    const p = ep.list[ep.sel];
    if (!p) {
      epMeta.textContent = "";
      epDesc.textContent = scroll ? "Aucun programme connu pour cette chaîne." : "Chargement…";
      epAct.classList.add("hidden");
      return;
    }
    epMeta.textContent = `${p.title || "—"} · ${fmtDay(p.start)} ${fmtClock(p.start)} – ${fmtClock(p.end)}`;
    epDesc.textContent = p.desc || "Pas de description pour ce programme.";
    const a = epgAction(p);
    epAct.classList.toggle("hidden", !a);
    if (a) epAct.textContent = "OK · " + a.label;
    epTrack.children[ep.sel]?.scrollIntoView({ inline: "center", block: "nearest", behavior: scroll ? "auto" : "smooth" });
  }

  // ---------------------------------------------------------------- épisodes
  async function playEpisode(i) {
    if (!eps || i < 0 || i >= eps.length || state.dead) return;
    clearInterval(state.nextTimer);
    nextCard.classList.add("hidden");
    saveProgress();
    const e = eps[i];
    state.epIndex = i;
    let startAt = 0;
    try { startAt = await api.getProgress("episode", e.id); } catch {}
    state.o = { ...state.o, id: e.id, title: e.label, logo: e.logo, ext: e.ext, startAt };
    state.triedAlt = false;
    state.retry = 0;
    titleEl.textContent = e.label;
    seek.value = "0";
    timeEl.textContent = "0:00";
    flash(e.label);
    start();
  }

  function openEpisodes() {
    const body = h("div", { class: "catlist" }, eps.map((e, i) =>
      h("button", { class: "cat-row" + (i === state.epIndex ? " on" : ""), onClick: () => { layer2.close(); playEpisode(i); } }, h("span", null, e.label))));
    const layer2 = sheet({ title: "Épisodes", content: body });
    setTimeout(() => body.querySelector(".cat-row.on")?.scrollIntoView({ block: "center" }), 100);
  }

  /** Carte « épisode suivant dans N s » à la fin d'un épisode. */
  function showNextUp() {
    const e = eps[state.epIndex + 1];
    let n = 8;
    const label = h("div", { class: "pn-title" });
    const draw = () => (label.textContent = `Épisode suivant dans ${n} s`);
    draw();
    nextCard.replaceChildren(
      h("div", { class: "pn-tag" }, "À suivre"),
      label,
      h("div", { class: "pn-ep" }, e.label),
      h("div", { class: "row" },
        h("button", { class: "btn", onClick: () => playEpisode(state.epIndex + 1) }, "Lire maintenant"),
        h("button", { class: "btn ghost", onClick: () => { clearInterval(state.nextTimer); nextCard.classList.add("hidden"); root.classList.add("ui"); } }, "Annuler")));
    nextCard.classList.remove("hidden");
    root.classList.add("ui");
    if (document.body.classList.contains("kbd")) setTimeout(() => nextCard.querySelector(".btn")?.focus(), 50);
    clearInterval(state.nextTimer);
    state.nextTimer = setInterval(() => {
      n--;
      if (n <= 0) { clearInterval(state.nextTimer); playEpisode(state.epIndex + 1); } else draw();
    }, 1000);
  }

  async function loadEpg() {
    clearTimeout(state.epgTimer);
    if (!isLive || state.o.localId) return;
    const id = state.o.id;
    try {
      const list = await api.getEpg(id);
      if (id !== state.o.id) return;
      const now = Date.now() / 1000;
      const cur = list.find((e) => e.start <= now && e.end > now);
      const next = list.find((e) => e.start >= (cur ? cur.end : now));
      if (cur) {
        subEl.textContent = `${fmtClock(cur.start)}–${fmtClock(cur.end)}  ${cur.title}` + (next ? `   ›  ${next.title}` : "");
        epgBar.firstChild.style.width = Math.min(100, ((now - cur.start) / (cur.end - cur.start)) * 100) + "%";
      } else subEl.textContent = "";
    } catch {
      /* pas de guide : on ignore */
    }
    state.epgTimer = setTimeout(loadEpg, 60000);
  }

  // ---------------------------------------------------------------- progression
  function saveProgress(done = false) {
    if (isLive || state.o.catchup || state.o.localId || !isFinite(video.duration) || video.duration <= 0) return;
    const pos = done ? video.duration : video.currentTime;
    api.saveProgress({
      kind: state.o.kind === "series" ? "series" : state.o.kind,
      id: state.o.id,
      title: state.o.title,
      logo: state.o.logo,
      ext: state.o.ext,
      pos,
      dur: video.duration,
      seriesId: state.o.seriesId,
    }).catch(() => {});
  }
  state.saveTimer = setInterval(() => !video.paused && saveProgress(), 10000);

  // ---------------------------------------------------------------- enregistrement live
  async function toggleRecord() {
    if (state.recording) {
      await api.pauseDownload(state.recording);
      state.recording = null;
      recBtn.classList.remove("on");
      toast("Enregistrement terminé — voir Téléchargements");
      return;
    }
    try {
      const r = await api.startDownload({ kind: "live", id: state.o.id, title: state.o.title, logo: state.o.logo });
      state.recording = r.id;
      recBtn.classList.add("on");
      toast("Enregistrement démarré");
    } catch (e) {
      toast(errMsg(e));
    }
  }

  // ---------------------------------------------------------------- menu
  function openMenu() {
    const body = h("div", { class: "menu" });
    const section = (title, options, current, onPick) => {
      body.append(h("div", { class: "menu-sec" }, title));
      const row = h("div", { class: "chips" });
      options.forEach(([label, val]) => {
        const c = h("button", { class: "chip" + (val === current ? " on" : ""), onClick: () => { onPick(val); layer.close(); } }, label);
        row.append(c);
      });
      body.append(row);
    };
    if (!isLive) section("Vitesse", [["0.5×", 0.5], ["0.75×", 0.75], ["1×", 1], ["1.25×", 1.25], ["1.5×", 1.5], ["2×", 2]], video.playbackRate, (v) => { video.playbackRate = v; flash(v + "×"); });
    section("Format de l'image", [["Ajusté", 0], ["Remplir", 1], ["Étirer", 2]], state.aspect, (v) => {
      state.aspect = v;
      video.style.objectFit = ["contain", "cover", "fill"][v];
      state.native?.setResize(v);
    });
    if (state.native && state.nativeAudio?.length > 1)
      section("Piste audio", state.nativeAudio.map((t, i) => [[t.label || t.lang || "Piste " + (i + 1), t.codec, t.ch > 0 ? t.ch + " canaux" : ""].filter(Boolean).join(" · "), i]), state.nativeAudio.findIndex((t) => t.sel), (v) => state.native?.selectAudio(v));
    if (state.hls && state.hls.audioTracks?.length > 1)
      section("Piste audio", state.hls.audioTracks.map((t, i) => [t.name || t.lang || "Piste " + (i + 1), i]), state.hls.audioTrack, (v) => (state.hls.audioTrack = v));
    if (state.hls && state.hls.subtitleTracks?.length)
      section("Sous-titres", [["Aucun", -1], ...state.hls.subtitleTracks.map((t, i) => [t.name || t.lang || "Sous-titres " + (i + 1), i])], state.hls.subtitleTrack, (v) => (state.hls.subtitleTrack = v));
    if (!isLive) {
      body.append(h("div", { class: "menu-sec" }, "Sous-titres (fichier .srt / .vtt)"));
      const fileIn = h("input", { type: "file", accept: ".srt,.vtt,text/vtt,application/x-subrip", class: "hidden", onChange: async () => {
        const f = fileIn.files?.[0];
        if (!f) return;
        try { await loadSubs(f); layer.close(); } catch (e) { toast(errMsg(e)); }
      } });
      const row = h("div", { class: "chips" },
        h("button", { class: "chip", onClick: () => fileIn.click() }, "Charger un fichier…"),
        state.subCues.length ? h("button", { class: "chip", onClick: () => { shiftSubs(-0.5); } }, "Décaler −0,5 s") : null,
        state.subCues.length ? h("button", { class: "chip", onClick: () => { shiftSubs(0.5); } }, "Décaler +0,5 s") : null,
        state.subCues.length ? h("button", { class: "chip", onClick: () => { clearSubs(); layer.close(); } }, "Retirer") : null,
        fileIn);
      body.append(row);
      if (state.subCues.length) body.append(h("div", { class: "muted small" }, "Décalage actuel : " + (state.subDelay >= 0 ? "+" : "") + state.subDelay.toFixed(1) + " s"));
    }
    if (isLive && !state.o.localId)
      section("Format du flux", [["HLS (m3u8)", "m3u8"], ["MPEG-TS", "ts"]], state.fmtOverride || (state.info?.format === "ts" ? "ts" : "m3u8"), (v) => { state.fmtOverride = v; state.triedAlt = true; start(); });
    if (state.info?.format === "hls" && canNativeHls) {
      const curEng = state.hlsEngineOverride || cfg.hls_engine || "auto";
      section("Moteur HLS", [["Auto (recommandé)", "auto"], ["Natif (Dolby E-AC-3)", "native"], ["hls.js", "hlsjs"]], curEng, (v) => {
        state.hlsEngineOverride = v;
        start();
      });
    }
    section(
      "Mémoire tampon (anti-coupure)",
      [["Court (~3 s)", "low"], ["Équilibré (~12 s)", "normal"], ["Élevé (~25 s)", "high"], ["Maximum (~45 s)", "max"]],
      cfg.buffer_mode || "normal",
      async (v) => {
        cfg.buffer_mode = v;
        try { const s = await api.getSettings(); s.buffer_mode = v; await api.setSettings(s); } catch {}
        flash("Tampon : " + ({ low: "Court", normal: "Équilibré", high: "Élevé", max: "Maximum" }[v] || v));
        start();
      }
    );
    section("État du tampon à l'écran", [["Masqué", false], ["Affiché", true]], Boolean(cfg.show_stream_stats), async (v) => {
      cfg.show_stream_stats = v;
      updateStatsPill();
      try { const s = await api.getSettings(); s.show_stream_stats = v; await api.setSettings(s); } catch {}
    });
    if (!state.o.localId && !state.o.catchup) {
      body.append(h("div", { class: "menu-sec" }, "Diagnostic & stabilité"));
      body.append(h("div", { class: "chips" },
        h("button", { class: "chip", onClick: () => { layer.close(); runStreamCheck(); } }, "Vérifier ce flux…")));
    }
    section("Minuteur de veille", [["Désactivé", 0], ["15 min", 15], ["30 min", 30], ["60 min", 60], ["90 min", 90]], state.sleepMin || 0, (m) => {
      clearTimeout(state.sleepTimer);
      state.sleepMin = m;
      if (m) {
        state.sleepTimer = setTimeout(() => { video.pause(); toast("Minuteur de veille : lecture arrêtée"); close(); }, m * 60000);
        toast(`Arrêt dans ${m} min`);
      }
    });
    const layer = sheet({ title: "Options de lecture", content: body });
  }

  async function runStreamCheck() {
    if (state.dead || state.o.localId) return;
    // Libère la connexion pendant l'analyse pour ne pas saturer un compte limité à 1 connexion simultanée
    state.checkingStream = true;
    const resumeAt = !isLive && isFinite(video.currentTime) ? video.currentTime : 0;
    destroyEngine();
    spinner.classList.add("on");

    const box = h("div", { class: "ask" },
      h("div", { class: "row" }, h("div", { class: "spin" }), h("span", null, "Analyse du serveur, des codecs et du débit en cours…")));
    let closed = false;
    const resume = () => {
      if (closed) return;
      closed = true;
      state.checkingStream = false;
      if (!state.dead) {
        if (resumeAt > 3) state.o.startAt = resumeAt;
        start();
      }
    };
    const diagLayer = sheet({ title: "Vérification du flux", content: box, onClose: resume });

    try {
      const fmt = state.fmtOverride || (state.info?.format === "ts" ? "ts" : null);
      const d = await api.checkStream({ kind: state.o.kind, id: state.o.id, ext: state.o.ext || null, format: fmt });
      spinner.classList.remove("on");
      if (closed || state.dead) return;

      const kv = (k, v, cls = "") => v ? h("div", { class: "kv" }, h("span", null, k), h("b", { class: cls }, v)) : null;
      const gradeLabel = { ok: "Stable", warn: "À optimiser", bad: "Instable / saturé" }[d.grade] || "Analysé";
      const ratioTxt = d.speed_ratio > 0 ? `${d.speed_mbps} Mb/s (requis ~${d.bitrate_mbps} Mb/s · marge ×${d.speed_ratio})` : `${d.speed_mbps} Mb/s`;
      const segTxt = d.segment_sec > 0 ? `${d.segment_sec} s (réserve serveur ${d.window_sec} s)` : "";

      box.replaceChildren(
        h("div", { class: "card", style: { margin: 0 } },
          kv("Diagnostic", gradeLabel, d.grade),
          kv("Format testé", d.format + (d.redirected ? " · Edge redirigé" : "")),
          kv("Temps de réponse", `${d.latency_ms} ms`, d.latency_ms > 2200 ? "warn" : "ok"),
          kv("Débit mesuré", ratioTxt, d.speed_ratio > 0 && d.speed_ratio < 1.15 ? "bad" : "ok"),
          kv("Découpage HLS", segTxt),
          kv("Vidéo détectée", d.video_codec || "—"),
          kv("Audio détecté", d.audio_codec || "—", d.dolby_audio ? "warn" : ""),
          kv("Connexions compte", d.connections)),
        h("div", { class: "diag-advice" },
          ...(d.advice || []).map((a) => h("div", { class: "hint" }, a))),
        h("div", { class: "row wrap" },
          cfg.buffer_mode !== "high" && cfg.buffer_mode !== "max"
            ? h("button", { class: "btn ghost", onClick: async () => {
                cfg.buffer_mode = "high";
                try { const s = await api.getSettings(); s.buffer_mode = "high"; await api.setSettings(s); } catch {}
                toast("Tampon passé sur « Élevé (~25 s) »", 2200);
                diagLayer.close();
              } }, "Activer tampon Élevé")
            : null,
          h("button", { class: "btn", onClick: () => diagLayer.close() }, "Reprendre la lecture"))
      );
    } catch (e) {
      spinner.classList.remove("on");
      if (closed || state.dead) return;
      box.replaceChildren(
        h("p", { class: "muted" }, "Échec de la vérification : " + errMsg(e)),
        h("button", { class: "btn", onClick: () => diagLayer.close() }, "Fermer")
      );
    }
  }

  // ---------------------------------------------------------------- sous-titres externes
  function parseSubs(text) {
    const cues = [];
    const re = /(?:(\d+):)?(\d+):(\d+)[.,](\d+)\s*-->\s*(?:(\d+):)?(\d+):(\d+)[.,](\d+)/;
    const t = (h1, m, sec, ms) => (+(h1 || 0)) * 3600 + +m * 60 + +sec + +String(ms).padEnd(3, "0").slice(0, 3) / 1000;
    for (const block of text.replace(/\r/g, "").split(/\n\n+/)) {
      const lines = block.split("\n");
      const i = lines.findIndex((l) => re.test(l));
      if (i < 0) continue;
      const m = lines[i].match(re);
      const body = lines.slice(i + 1).join("\n").replace(/<(?!\/?(b|i|u)\b)[^>]+>/gi, "").trim();
      if (body) cues.push({ start: t(m[1], m[2], m[3], m[4]), end: t(m[5], m[6], m[7], m[8]), text: body });
    }
    return cues;
  }
  function drawSubs() {
    if (!state.subTrack) {
      state.subTrack = video.addTextTrack("subtitles", "Sous-titres", "fr");
    }
    const tr = state.subTrack;
    for (const c of [...(tr.cues || [])]) tr.removeCue(c);
    for (const c of state.subCues) {
      const a = Math.max(0, c.start + state.subDelay);
      const b = Math.max(a + 0.05, c.end + state.subDelay);
      try { tr.addCue(new VTTCue(a, b, c.text)); } catch {}
    }
    tr.mode = state.subCues.length ? "showing" : "disabled";
  }
  async function loadSubs(file) {
    const buf = await file.arrayBuffer();
    let text = new TextDecoder("utf-8").decode(buf);
    if (text.includes("\uFFFD")) text = new TextDecoder("windows-1252").decode(buf);
    const cues = parseSubs(text);
    if (!cues.length) throw new Error("Aucun sous-titre lisible dans ce fichier");
    state.subCues = cues;
    state.subDelay = 0;
    drawSubs();
    toast(`${cues.length} sous-titres chargés`, 1800);
  }
  function shiftSubs(d) {
    state.subDelay = Math.round((state.subDelay + d) * 10) / 10;
    drawSubs();
    flash("Sous-titres " + (state.subDelay >= 0 ? "+" : "") + state.subDelay.toFixed(1) + " s");
  }
  function clearSubs() {
    state.subCues = [];
    drawSubs();
  }

  // ---------------------------------------------------------------- cycle de vie
  async function wakeLock() {
    try { state.wake = await navigator.wakeLock?.request("screen"); } catch {}
  }
  const onVis = () => document.visibilityState === "visible" && wakeLock();
  document.addEventListener("visibilitychange", onVis);
  wakeLock();

  const layer = openLayer(() => teardown());
  function close() { layer.close(); }
  function teardown() {
    if (state.dead) return;
    state.dead = true;
    saveProgress();
    clearInterval(state.saveTimer);
    clearInterval(state.wd);
    clearInterval(state.statsTimer);
    clearInterval(state.cushionTimer);
    clearInterval(state.nextTimer);
    clearTimeout(state.retryTimer);
    clearTimeout(state.okTimer);
    clearTimeout(state.numTimer);
    clearTimeout(state.epgTimer);
    clearTimeout(state.uiTimer);
    clearTimeout(state.sleepTimer);
    clearTimeout(ep.timer);
    document.removeEventListener("keydown", onKey);
    document.removeEventListener("visibilitychange", onVis);
    if (state.recording) api.pauseDownload(state.recording).catch(() => {});
    try { state.wake?.release(); } catch {}
    destroyEngine();
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
    screen.orientation?.unlock?.();
    root.remove();
    if (current === handle) current = null;
    window.dispatchEvent(new Event("player-close"));
  }
  const handle = { destroy: () => { closeEpg(); layer.close(); } };
  current = handle;

  try { cfg = { ...cfg, ...(await api.getSettings()) }; } catch {}

  // reprise de lecture
  if (!isLive && !o.catchup && !o.localId && o.startAt == null) {
    try { state.o.startAt = await api.getProgress(o.kind === "series" ? "series" : o.kind, o.id); } catch {}
  }
  if (state.dead) return;
  start();
  loadEpg();
}
