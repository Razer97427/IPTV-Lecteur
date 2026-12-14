import { api } from "../api.js";
import { h, icon, logo, fmtTime } from "../util.js";
import { openPlayer } from "../player.js";
import { tmdbFor } from "../tmdb.js";
import { openDetail } from "./detail.js";

export function createHome(app) {
  const el = h("div", { class: "home" });

  const row = (title, children, onMore) =>
    children.length
      ? h("section", { class: "hrow" },
          h("div", { class: "hrow-head" }, h("h3", null, title), onMore ? h("button", { class: "link", onClick: onMore }, "Tout voir") : null),
          h("div", { class: "hscroll" }, children))
      : null;

  const histCard = (x, reload) =>
    h("div", { class: "hcard wide", tabindex: "0", onClick: () => openPlayer({ kind: x.kind, id: x.id, title: x.title, logo: x.logo, ext: x.ext, seriesId: x.series_id }) },
      h("div", { class: "hthumb" }, logo(x.logo, x.title, "wide"),
        h("div", { class: "ep-prog" }, h("i", { style: { width: Math.min(100, (x.pos / x.dur) * 100) + "%" } })),
        h("button", { class: "x", onClick: async (e) => { e.stopPropagation(); await api.removeHistory(x.kind, x.id); reload(); } }, icon("close", 14))),
      h("div", { class: "hcard-title" }, x.title),
      h("div", { class: "hcard-sub" }, `${fmtTime(x.pos)} / ${fmtTime(x.dur)}`));

  const posterCard = (it) =>
    h("div", { class: "hcard", tabindex: "0", onClick: () => openDetail(it, app) },
      h("div", { class: "hthumb tall" }, logo(it.logo, it.name, "pimg"), Number(it.rating) > 0 ? h("span", { class: "badge" }, "★ " + Number(it.rating).toFixed(1)) : null),
      h("div", { class: "hcard-title" }, it.name));

  const chanCard = (it, idx, total) =>
    h("div", { class: "hcard chan", tabindex: "0", onClick: () => openPlayer({ kind: "live", id: it.id, title: it.name, logo: it.logo, ext: it.ext, archive: it.archive, ctx: { kind: "live", cat: "fav", query: "", sort: null, index: idx, total } }) },
      h("div", { class: "hthumb sq" }, logo(it.logo, it.name, "sq")), h("div", { class: "hcard-title" }, it.name));

  /** Bannière : un film récent mis en avant (fond HD depuis la fiche si disponible). */
  function hero(it) {
    const bg = h("div", { class: "hh-bg", style: it.logo ? { backgroundImage: `url("${it.logo}")` } : {} });
    const plot = h("p", { class: "hh-plot" });
    const meta = h("div", { class: "meta" },
      it.year ? h("span", { class: "chip static" }, it.year) : null,
      Number(it.rating) > 0 ? h("span", { class: "chip static" }, "★ " + Number(it.rating).toFixed(1)) : null,
      it.ext ? h("span", { class: "chip static" }, it.ext.toUpperCase()) : null);
    const node = h("section", { class: "hh" },
      bg, h("div", { class: "hh-fade" }),
      h("div", { class: "hh-poster" }, logo(it.logo, it.name, "pimg")),
      h("div", { class: "hh-content" },
        h("span", { class: "hh-tag" }, "À l'affiche"),
        h("h2", { class: "hh-title" }, it.name), meta, plot,
        h("div", { class: "actions" },
          h("button", { class: "btn", onClick: () => openPlayer({ kind: "vod", id: it.id, title: it.name, logo: it.logo, ext: it.ext }) }, icon("play", 18), " Lire"),
          h("button", { class: "btn ghost", onClick: () => openDetail(it, app) }, "Détails"))));
    const fromTmdb = (needPlot, needBg) => {
      if (!needPlot && !needBg) return;
      tmdbFor("vod", it).then((t) => {
        if (!t) return;
        if (needPlot && t.plot) plot.textContent = t.plot;
        if (needBg && t.backdrop) { bg.style.backgroundImage = `url("${t.backdrop}")`; bg.classList.add("sharp"); }
      });
    };
    if (app.profile?.kind === "xtream") {
      api.getVodInfo(it.id).then((i) => {
        plot.textContent = i.plot || "";
        if (i.backdrop) { bg.style.backgroundImage = `url("${i.backdrop}")`; bg.classList.add("sharp"); }
        fromTmdb(!i.plot, !i.backdrop);
      }).catch(() => fromTmdb(true, true));
    } else {
      fromTmdb(true, true);
    }
    return node;
  }

  async function load() {
    const [hist, favs, vods, series, top] = await Promise.all([
      api.getHistory(20).catch(() => []),
      api.getItems({ kind: "live", cat: "fav", limit: 20 }).catch(() => ({ items: [], total: 0 })),
      api.getItems({ kind: "vod", cat: "recent", limit: 24 }).catch(() => ({ items: [] })),
      api.getItems({ kind: "series", cat: "recent", limit: 24 }).catch(() => ({ items: [] })),
      api.getItems({ kind: "vod", cat: "all", sort: "rating", limit: 24 }).catch(() => ({ items: [] })),
    ]);
    const featured = vods.items.filter((i) => i.logo)[Math.floor(Math.random() * 6)] || vods.items.find((i) => i.logo);
    const sections = [
      featured ? hero(featured) : null,
      row("Reprendre la lecture", hist.map((x) => histCard(x, load))),
      row("Mes chaînes favorites", favs.items.map((it, i) => chanCard(it, i, favs.total)), () => app.goTab("live")),
      row("Films récents", vods.items.map(posterCard), () => app.goTab("vod")),
      row("Séries récentes", series.items.map(posterCard), () => app.goTab("series")),
      row("Films les mieux notés", top.items.map(posterCard), () => app.goTab("vod")),
    ].filter(Boolean);
    el.replaceChildren(...(sections.length ? sections : [h("div", { class: "empty" }, h("p", null, "Bienvenue !"), h("p", { class: "muted" }, "Va dans Chaînes, Films ou Séries pour commencer."))]));
  }

  return { el, mount: load, refresh: load, destroy() {} };
}
