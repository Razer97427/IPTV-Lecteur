import { api } from "../api.js";
import { h, icon, logo, toast, errMsg, fmtTime, copyStreamLink } from "../util.js";
import { openLayer, sheet } from "../nav.js";
import { qualitySection } from "../quality.js";
import { focusFirst } from "../focus.js";
import { openPlayer } from "../player.js";
import { tmdbFor } from "../tmdb.js";

/** Fiche film / série (plein écran). `app.profile` indique le type de profil. */
const srcName = (s) => (s === "tvdb" ? "TVDB" : s === "cinemeta" ? "Cinemeta" : "TMDB");

export async function openDetail(item, app) {
  const isSeries = item.kind === "series";
  const isXtream = app.profile?.kind === "xtream";
  const root = h("div", { class: "detail" });
  document.body.append(root);
  requestAnimationFrame(() => root.classList.add("open"));
  const layer = openLayer(() => { root.classList.remove("open"); setTimeout(() => root.remove(), 220); });

  const heroImg = h("div", { class: "hero-bg", style: item.logo ? { backgroundImage: `url("${item.logo}")` } : {} });
  const meta = h("div", { class: "meta" });
  const plot = h("p", { class: "plot" });
  const extra = h("div", { class: "extra" });
  const qual = h("div");
  const showPlot = (t) => {
    const txt = (t || "").trim();
    plot.textContent = txt || "Aucune description fournie par le serveur pour ce titre.";
    plot.classList.toggle("muted", !txt);
  };
  const actions = h("div", { class: "actions" });
  const episodes = h("div", { class: "episodes" });
  const favBtn = h("button", { class: "btn ghost sq" + (item.fav ? " on" : ""), onClick: async () => {
    item.fav = await api.toggleFavorite(item.kind, item.id);
    favBtn.classList.toggle("on", item.fav);
  } }, icon("heart", 20));

  root.append(
    h("div", { class: "detail-scroll" },
      h("div", { class: "hero" }, heroImg, h("div", { class: "hero-fade" })),
      h("div", { class: "detail-body" },
        h("div", { class: "d-head" }, h("div", { class: "d-poster" }, logo(item.logo, item.name, "pimg")),
          h("div", { class: "d-title" }, h("h2", null, item.name), meta)),
        actions, plot, extra, qual, episodes)),
    h("button", { class: "back-fab", onClick: () => layer.close() }, icon("back", 24))
  );

  const chip = (t) => (t ? h("span", { class: "chip static" }, t) : null);
  const setMeta = (arr) => meta.replaceChildren(...arr.filter(Boolean).map(chip));
  setMeta([item.year, Number(item.rating) > 0 ? "★ " + Number(item.rating).toFixed(1) : null, !isSeries && item.ext ? item.ext.toUpperCase() : null]);

  // ------------------------------------------------------------ film
  if (!isSeries) {
    let info = null;
    const saved = await api.getProgress("vod", item.id).catch(() => 0);
    const playBtn = h("button", { class: "btn big grow", onClick: () => openPlayer({ kind: "vod", id: item.id, title: item.name, logo: item.logo, ext: info?.ext || item.ext }) },
      icon("play", 20), saved > 5 ? ` Reprendre à ${fmtTime(saved)}` : " Lire");
    const dlBtn = h("button", { class: "btn ghost sq", onClick: async () => {
      try {
        await api.startDownload({ kind: "vod", id: item.id, ext: info?.ext || item.ext, title: item.name, logo: item.logo });
        toast("Téléchargement ajouté");
      } catch (e) { toast(errMsg(e), 4000); }
    } }, icon("download", 20));
    const copyBtn = h("button", { class: "btn ghost sq", title: "Copier le lien", onClick: () => copyStreamLink(api, { kind: "vod", id: item.id, ext: info?.ext || item.ext }) }, icon("copy", 20));
    actions.append(playBtn, dlBtn, copyBtn, favBtn);
    focusFirst(root, ".actions .btn");
    // Secours TMDB quand le fournisseur ne donne ni description ni fond.
    // Si le fournisseur a déjà tout, on interroge quand même TMDB / TVDB (clés de l'utilisateur) pour avoir le résumé en français.
    const tmdbFill = async (needPlot, needBg, year) => {
      const t = await tmdbFor("vod", item, year, !needPlot && !needBg);
      if (!t) return;
      if (t.plot && (needPlot || t.source !== "cinemeta")) { showPlot(t.plot); extra.append(h("p", { class: "muted small" }, "Description : " + srcName(t.source))); }
      if (needBg && t.backdrop) heroImg.style.backgroundImage = `url("${t.backdrop}")`;
      else if (needBg && t.poster && !item.logo) heroImg.style.backgroundImage = `url("${t.poster}")`;
      if (!Number(item.rating) && t.rating) setMeta([t.year || item.year, "★ " + t.rating, item.ext ? item.ext.toUpperCase() : null]);
    };
    if (isXtream) {
      api.getVodInfo(item.id).then((i) => {
        info = i;
        tmdbFill(!i.plot, !i.backdrop && !i.cover && !item.logo, i.release?.slice(0, 4));
        if (i.cover && !item.logo) heroImg.style.backgroundImage = `url("${i.cover}")`;
        if (i.backdrop) heroImg.style.backgroundImage = `url("${i.backdrop}")`;
        showPlot(i.plot);
        setMeta([i.release?.slice(0, 4) || item.year, Number(i.rating) > 0 ? "★ " + Number(i.rating).toFixed(1) : null, i.duration, i.genre]);
        extra.replaceChildren(
          i.director ? h("p", null, h("b", null, "Réalisateur : "), i.director) : null,
          i.cast ? h("p", null, h("b", null, "Distribution : "), i.cast) : null);
        qual.replaceChildren(qualitySection(i.tech, { kind: "vod", id: item.id, ext: i.ext || item.ext }));
      }).catch((e) => { plot.textContent = "Description indisponible : " + errMsg(e); plot.classList.add("muted"); tmdbFill(true, !item.logo); qual.replaceChildren(qualitySection(null, { kind: "vod", id: item.id, ext: item.ext })); });
    } else {
      showPlot("");
      qual.replaceChildren(qualitySection(null, { kind: "vod", id: item.id, ext: item.ext }));
      tmdbFill(true, !item.logo);
    }
    return;
  }

  // ------------------------------------------------------------ série (Xtream ou playlist M3U : épisodes regroupés)
  actions.append(favBtn);
  episodes.append(h("div", { class: "muted pad" }, "Chargement des épisodes…"));
  let info;
  try { info = await api.getSeriesInfo(item.id); } catch (e) { episodes.replaceChildren(h("div", { class: "muted pad" }, errMsg(e))); return; }
  if (info.cover && !item.logo) heroImg.style.backgroundImage = `url("${info.cover}")`;
  if (info.backdrop) heroImg.style.backgroundImage = `url("${info.backdrop}")`;
  showPlot(info.plot);
  setMeta([info.release?.slice(0, 4) || item.year, Number(info.rating) > 0 ? "★ " + Number(info.rating).toFixed(1) : null, info.genre, info.seasons.length ? info.seasons.length + " saison" + (info.seasons.length > 1 ? "s" : "") : null]);
  extra.replaceChildren(info.cast ? h("p", null, h("b", null, "Distribution : "), info.cast) : null);
  {
    const needPlot = !info.plot, needBg = !info.backdrop && !info.cover && !item.logo;
    tmdbFor("series", item, info.release?.slice(0, 4), !needPlot && !needBg).then((t) => {
      if (!t) return;
      if (t.plot && (needPlot || t.source !== "cinemeta")) { showPlot(t.plot); extra.append(h("p", { class: "muted small" }, "Description : " + srcName(t.source))); }
      if (!info.backdrop && t.backdrop) heroImg.style.backgroundImage = `url("${t.backdrop}")`;
    });
  }

  const hist = await api.getHistory(300).catch(() => []);
  const prog = new Map(hist.filter((x) => x.kind === "episode").map((x) => [x.id, x]));
  if (!info.seasons.length) { episodes.replaceChildren(h("div", { class: "muted pad" }, "Aucun épisode disponible.")); return; }

  let seasonIdx = 0;
  // reprend sur la saison de l'épisode le plus récemment regardé
  const last = hist.find((x) => x.kind === "episode" && x.seriesId === item.id);
  if (last) info.seasons.forEach((s, i) => { if (s.episodes.some((e) => e.id === last.id)) seasonIdx = i; });

  const pad2 = (n) => String(n).padStart(2, "0");
  // liste à plat de tous les épisodes : sert aux boutons précédent/suivant et à l'enchaînement automatique
  const flat = info.seasons.flatMap((s) => s.episodes.map((e) => ({ id: e.id, ext: e.ext, logo: e.image || item.logo, label: `${item.name} · S${pad2(s.number)}E${pad2(e.num)}` + (e.title ? " — " + e.title : "") })));
  const chips = h("div", { class: "chips scroll" });
  const list = h("div", { class: "eplist" });
  const draw = () => {
    chips.replaceChildren(...info.seasons.map((s, i) => h("button", { class: "chip" + (i === seasonIdx ? " on" : ""), onClick: () => { seasonIdx = i; draw(); } }, "Saison " + s.number)));
    const s = info.seasons[seasonIdx];
    list.replaceChildren(...s.episodes.map((e) => {
      const label = `${item.name} · S${String(s.number).padStart(2, "0")}E${String(e.num).padStart(2, "0")}`;
      const p = prog.get(e.id);
      const full = label + (e.title ? " — " + e.title : "");
      const play = () => openPlayer({ kind: "episode", id: e.id, title: full, logo: e.image || item.logo, ext: e.ext, seriesId: item.id, episodes: flat, epIndex: flat.findIndex((x) => x.id === e.id) });
      const download = async () => {
        try { await api.startDownload({ kind: "episode", id: e.id, ext: e.ext, title: full, logo: e.image || item.logo }); toast("Téléchargement ajouté"); } catch (err) { toast(errMsg(err), 4000); }
      };
      const copy = () => copyStreamLink(api, { kind: "episode", id: e.id, ext: e.ext });
      // fiche de l'épisode : résumé + qualité du fichier, avant de lancer la lecture
      const showInfo = () => {
        let layer;
        const act = (fn) => () => { layer.close(); setTimeout(fn, 60); };
        const body = h("div", { class: "ep-info" },
          h("div", { class: "muted small" }, [e.duration, p ? "vu jusqu'à " + fmtTime(p.pos) : null].filter(Boolean).join(" · ")),
          e.plot ? h("p", { class: "ep-plot" }, e.plot) : null,
          qualitySection(e.tech, { kind: "episode", id: e.id, ext: e.ext }),
          h("div", { class: "actions" },
            h("button", { class: "btn big grow", onClick: act(play) }, icon("play", 20), p && p.pos > 5 ? ` Reprendre à ${fmtTime(p.pos)}` : " Lire"),
            h("button", { class: "btn ghost sq", title: "Télécharger", onClick: download }, icon("download", 20)),
            h("button", { class: "btn ghost sq", title: "Copier le lien", onClick: copy }, icon("copy", 20))));
        layer = sheet({ title: `S${pad2(s.number)}E${pad2(e.num)}` + (e.title ? " · " + e.title : ""), content: body });
      };
      const btn = (name, title, fn) => h("button", { class: "icon-btn", title, onClick: (ev) => { ev.stopPropagation(); fn(); } }, icon(name, 20));
      return h("div", { class: "ep", tabindex: "0", onClick: play },
        h("div", { class: "ep-thumb" }, logo(e.image || item.logo, e.title, "wide"), p ? h("div", { class: "ep-prog" }, h("i", { style: { width: Math.min(100, (p.pos / p.dur) * 100) + "%" } })) : null),
        h("div", { class: "ep-main" }, h("div", { class: "ep-title" }, `${e.num}. ${e.title || "Épisode " + e.num}`), h("div", { class: "ep-sub" }, [e.duration, e.plot].filter(Boolean).join(" · "))),
        btn("info", "Infos et qualité", showInfo), btn("copy", "Copier le lien", copy), btn("download", "Télécharger", download));
    }));
  };
  episodes.replaceChildren(chips, list);
  draw();
  focusFirst(root, ".ep");
}
