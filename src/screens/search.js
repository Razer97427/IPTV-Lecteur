import { api } from "../api.js";
import { h, icon, logo, toast, errMsg, debounce } from "../util.js";
import { openLayer } from "../nav.js";
import { openPlayer } from "../player.js";
import { openDetail } from "./detail.js";
import { focusFirst } from "../focus.js";

/** Recherche globale : chaînes, films et séries en une seule fois. */
export function openSearch(app) {
  const root = h("div", { class: "gsearch" });
  const input = h("input", { class: "search", type: "search", placeholder: "Chercher une chaîne, un film, une série…", autocomplete: "off", spellcheck: "false" });
  const out = h("div", { class: "gs-out" }, h("div", { class: "empty" }, h("p", null, "Tape au moins 2 lettres.")));
  root.append(
    h("div", { class: "g-top" },
      h("button", { class: "icon-btn", onClick: () => layer.close() }, icon("back", 24)),
      h("div", { class: "search-wrap grow" }, icon("search", 18), input)),
    out);
  document.body.append(root);
  requestAnimationFrame(() => root.classList.add("open"));
  const layer = openLayer(() => { root.classList.remove("open"); setTimeout(() => root.remove(), 200); });
  setTimeout(() => input.focus(), 150);

  const section = (title, total, cards) =>
    cards.length
      ? h("section", { class: "hrow" },
          h("div", { class: "hrow-head" }, h("h3", null, `${title} `, h("span", { class: "muted" }, total.toLocaleString("fr-FR")))),
          h("div", { class: "hscroll" }, cards))
      : null;

  const chanCard = (it, i, q, total) =>
    h("div", { class: "hcard chan", tabindex: "0", onClick: () => openPlayer({ kind: "live", id: it.id, title: it.name, logo: it.logo, ext: it.ext, archive: it.archive, ctx: { kind: "live", cat: "all", query: q, sort: null, index: i, total } }) },
      h("div", { class: "hthumb sq" }, logo(it.logo, it.name, "sq")), h("div", { class: "hcard-title" }, it.name));
  const posterCard = (it) =>
    h("div", { class: "hcard", tabindex: "0", onClick: () => openDetail(it, app) },
      h("div", { class: "hthumb tall" }, logo(it.logo, it.name, "pimg"), Number(it.rating) > 0 ? h("span", { class: "badge" }, "★ " + Number(it.rating).toFixed(1)) : null),
      h("div", { class: "hcard-title" }, it.name));

  let seq = 0;
  const run = debounce(async () => {
    const q = input.value.trim();
    if (q.length < 2) {
      out.replaceChildren(h("div", { class: "empty" }, h("p", null, "Tape au moins 2 lettres.")));
      return;
    }
    const my = ++seq;
    try {
      const r = await api.searchAll(q, 14);
      if (my !== seq) return;
      const parts = [
        section("Chaînes", r.live.total, r.live.items.map((it, i) => chanCard(it, i, q, r.live.total))),
        section("Films", r.vod.total, r.vod.items.map(posterCard)),
        section("Séries", r.series.total, r.series.items.map(posterCard)),
      ].filter(Boolean);
      out.replaceChildren(...(parts.length ? parts : [h("div", { class: "empty" }, h("p", null, "Aucun résultat."))]));
    } catch (e) {
      out.replaceChildren(h("div", { class: "empty" }, h("p", null, errMsg(e))));
    }
  }, 250);
  input.addEventListener("input", run);
  input.addEventListener("keydown", (e) => {
    if (e.key === "ArrowDown" && document.body.classList.contains("kbd")) focusFirst(out, ".hcard");
  });
  return layer;
}
