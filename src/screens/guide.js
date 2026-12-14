import { api, on } from "../api.js";
import { h, icon, logo, toast, errMsg, fmtClock, debounce } from "../util.js";
import { openLayer, sheet } from "../nav.js";
import { openPlayer } from "../player.js";
import { ensureUnlocked } from "../dialogs.js";
import { focusFirst } from "../focus.js";

let guideCat = { id: "all", name: "Toutes les chaînes" }; // conservé entre deux ouvertures
let searchMode = "chan"; // "chan" : on cherche une chaîne ; "prog" : on cherche un programme
/** À appeler au changement de profil : les catégories ne sont plus les mêmes. */
export function resetGuide() {
  guideCat = { id: "all", name: "Toutes les chaînes" };
}

const fmtDay = (ts) => {
  const d = new Date(ts * 1000);
  const t0 = new Date(); t0.setHours(0, 0, 0, 0);
  const diff = Math.round((new Date(d).setHours(0, 0, 0, 0) - t0.getTime()) / 86400000);
  if (diff === 0) return "Aujourd'hui";
  if (diff === 1) return "Demain";
  if (diff === -1) return "Hier";
  return d.toLocaleDateString("fr-FR", { weekday: "long", day: "numeric", month: "short" });
};

/** Guide TV : grille horaire des programmes (XMLTV), avec rappels, enregistrement programmé et replay. */
export async function openGuide(app) {
  const wide = document.documentElement.dataset.layout === "wide";
  const PPM = wide ? 5.2 : 3.6; // pixels par minute
  const LEFT = wide ? 170 : 108; // colonne des chaînes
  const PAGE = 30;
  const nowS = () => Date.now() / 1000;
  const T0 = Math.floor(nowS() / 1800) * 1800 - 90 * 60;
  const SPAN = 13 * 60; // minutes affichées
  const T1 = T0 + SPAN * 60;
  const totalW = SPAN * PPM;
  const x = (t) => Math.max(0, ((t - T0) / 60) * PPM);

  const st = { offset: 0, total: 0, loading: false };
  let chanQuery = ""; // recherche de chaîne en cours (sur toutes les chaînes, quelle que soit la catégorie choisie)

  // ---------------------------------------------------------------- DOM
  const root = h("div", { class: "guide" });
  const catBtn = h("button", { class: "tool grow", onClick: pickCat }, h("span", { class: "tool-label" }, guideCat.name), icon("chevron", 16));
  const searchIn = h("input", { class: "search", type: "search", autocomplete: "off", spellcheck: "false" });
  const modeBtn = h("button", { class: "tool", title: "Chercher une chaîne ou un programme", onClick: () => setMode(searchMode === "chan" ? "prog" : "chan") });
  const reloadBtn = h("button", { class: "tool icon", title: "Recharger le guide", onClick: () => init(true) }, icon("refresh", 18));
  const status = h("div", { class: "g-status hidden" });
  const rows = h("div", { class: "g-rows" });
  const times = h("div", { class: "g-times", style: { width: totalW + "px" } });
  const nowLine = h("div", { class: "g-now" });
  const moreBtn = h("button", { class: "btn ghost g-more hidden", onClick: () => loadMore() }, "Afficher plus de chaînes");
  const inner = h("div", { class: "g-inner", style: { width: LEFT + totalW + "px" } },
    h("div", { class: "g-head" }, h("div", { class: "g-corner", style: { width: LEFT + "px" } }), times),
    rows, nowLine);
  const scroll = h("div", { class: "g-scroll" }, inner, moreBtn);
  const results = h("div", { class: "g-results hidden" });
  root.append(
    h("div", { class: "g-top" },
      h("button", { class: "icon-btn", onClick: () => layer.close() }, icon("back", 24)),
      h("div", { class: "g-title" }, "Guide TV"),
      h("div", { class: "g-tools" }, catBtn, modeBtn, h("div", { class: "search-wrap g-search" }, icon("search", 18), searchIn), reloadBtn)),
    status, scroll, results);
  document.body.append(root);
  requestAnimationFrame(() => root.classList.add("open"));

  // repères horaires
  for (let t = T0; t < T1; t += wide ? 1800 : 3600) {
    times.append(h("div", { class: "g-tick", style: { left: x(t) + "px" } }, fmtClock(t)));
  }
  const placeNow = () => (nowLine.style.left = LEFT + x(nowS()) + "px");
  placeNow();
  const nowTimer = setInterval(placeNow, 30000);

  let unEpg = () => {};
  const layer = openLayer(() => {
    clearInterval(nowTimer);
    unEpg();
    root.classList.remove("open");
    setTimeout(() => root.remove(), 200);
  });

  // ---------------------------------------------------------------- données
  async function init(force = false) {
    status.classList.remove("hidden");
    status.textContent = "Chargement du guide…";
    unEpg();
    unEpg = await on("epg-progress", (t) => (status.textContent = t));
    let note = "";
    try {
      const r = await api.loadEpg(force);
      if (!r.programmes) note = "Aucun programme XMLTV pour tes chaînes : le guide affiche seulement le programme en cours et le suivant, quand le fournisseur les donne.";
    } catch (e) {
      const m = errMsg(e);
      if (!m.includes("déjà en cours")) note = m + " — affichage limité au programme en cours et au suivant.";
    }
    unEpg();
    unEpg = () => {};
    loadNote = note;
    statusNote();
    await loadMore(true);
    scroll.scrollLeft = Math.max(0, x(nowS() - 25 * 60));
    focusFirst(root, ".g-prog.now, .g-chan");
  }

  async function loadMore(reset = false) {
    if (st.loading) { if (reset) st.redo = true; return; } // un rechargement demandé pendant un chargement est rejoué ensuite
    st.loading = true;
    if (reset) { rows.replaceChildren(); st.offset = 0; st.total = 0; }
    moreBtn.disabled = true;
    try {
      const page = await api.getItems({ kind: "live", cat: chanQuery ? "all" : guideCat.id, query: chanQuery, offset: st.offset, limit: PAGE });
      st.total = page.total;
      const guide = page.items.length ? await api.getGuide(page.items.map((i) => i.id), T0, T1).catch(() => ({})) : {};
      page.items.forEach((it, i) => rows.append(rowEl(it, st.offset + i, guide[it.id] || [])));
      st.offset += page.items.length;
      if (!st.total && reset) rows.append(h("div", { class: "empty" }, h("p", null, chanQuery ? `Aucune chaîne ne correspond à « ${chanQuery} ».` : guideCat.id === "fav" ? "Aucune chaîne en favoris." : "Aucune chaîne dans cette sélection.")));
      if (reset) { statusNote(); }
    } catch (e) {
      toast(errMsg(e));
    }
    moreBtn.disabled = false;
    moreBtn.classList.toggle("hidden", st.offset >= st.total);
    st.loading = false;
    if (st.redo) { st.redo = false; loadMore(true); }
  }

  // ---------------------------------------------------------------- lignes
  function playChan(it, idx) {
    openPlayer({
      kind: "live", id: it.id, title: it.name, logo: it.logo, ext: it.ext,
      ctx: idx >= 0 ? { kind: "live", cat: chanQuery ? "all" : guideCat.id, query: chanQuery, sort: null, index: idx, total: st.total } : undefined,
    });
  }

  function rowEl(it, idx, progs) {
    const chan = h("div", { class: "g-chan", tabindex: "0", style: { width: LEFT + "px" }, onClick: () => playChan(it, idx) },
      logo(it.logo, it.name, "sq"), h("span", { class: "g-cname" }, it.name));
    const line = h("div", { class: "g-line", style: { width: totalW + "px" } });
    const t = nowS();
    if (!progs.length) line.append(h("div", { class: "g-none", style: { left: x(t - 20 * 60) + "px" } }, "Pas de programme"));
    for (const p of progs) {
      const a = Math.max(p.start, T0), b = Math.min(p.end, T1);
      const w = ((b - a) / 60) * PPM - 3;
      if (w < 6) continue;
      const cls = "g-prog" + (p.start <= t && p.end > t ? " now" : p.end <= t ? " past" : "");
      line.append(h("div", { class: cls, tabindex: "0", style: { left: x(a) + "px", width: w + "px" }, title: p.title, onClick: () => progMenu(it, idx, p) },
        h("div", { class: "g-ptitle" }, p.title || "—"),
        h("div", { class: "g-ptime" }, (p.end <= t && it.archive ? "↺ " : "") + fmtClock(p.start) + " – " + fmtClock(p.end))));
    }
    return h("div", { class: "g-row" }, chan, line);
  }

  // ---------------------------------------------------------------- fiche d'un programme
  function progMenu(it, idx, p) {
    const t = nowS();
    const isNow = p.start <= t && p.end > t;
    const isPast = p.end <= t;
    const chanName = it.name || it.chan_name;
    const body = h("div", { class: "pmenu" },
      h("div", { class: "pm-meta" }, `${fmtDay(p.start)} · ${fmtClock(p.start)} – ${fmtClock(p.end)} · ${chanName}`),
      p.desc ? h("p", { class: "pm-desc" }, p.desc) : h("p", { class: "muted small" }, "Pas de description pour ce programme."));
    const acts = h("div", { class: "pm-actions" });
    const go = (fn) => async () => { try { await fn(); } catch (e) { toast(errMsg(e), 4000); } };
    const add = (label, ic, fn, cls = "ghost") => acts.append(h("button", { class: "btn " + cls, onClick: go(async () => { await fn(); }) }, icon(ic, 18), " " + label));

    if (isNow) add("Regarder en direct", "play", () => { l.close(); playChan(it, idx); }, "");
    if (isPast) {
      if (it.archive) add("Revoir (replay)", "replay", () => {
        l.close();
        openPlayer({ kind: "live", id: it.id, title: `${p.title} — ${chanName}`, logo: it.logo, catchup: { start: p.start, end: p.end } });
      }, "");
      else acts.append(h("p", { class: "muted small" }, "Cette chaîne ne propose pas de replay."));
    }
    if (!isPast) {
      if (!isNow) add(`Me rappeler à ${fmtClock(p.start)}`, "bell", async () => {
        await api.addReminder({ chanId: it.id, chanName, logo: it.logo, title: p.title, start: p.start });
        toast(`Rappel programmé à ${fmtClock(p.start)} (l'appli doit rester ouverte)`, 3200);
      });
      add(isNow ? "Enregistrer la suite" : "Programmer l'enregistrement", "rec", async () => {
        await api.addSchedule({ chanId: it.id, chanName, logo: it.logo, title: p.title, start: p.start, end: p.end });
        toast(isNow ? "Enregistrement démarré" : "Enregistrement programmé (voir Hors-ligne)", 3000);
      });
      if (!isNow) add("Regarder la chaîne", "tv", () => { l.close(); playChan(it, idx); });
    }
    body.append(acts);
    const l = sheet({ title: p.title || "Programme", content: body });
    if (document.body.classList.contains("kbd")) setTimeout(() => acts.querySelector(".btn")?.focus(), 120);
  }

  // ---------------------------------------------------------------- catégories
  async function pickCat() {
    let cats = [], groups = [];
    try { [cats, groups] = await Promise.all([api.getCategories("live"), api.listGroups("live")]); } catch (e) { return toast(errMsg(e)); }
    const entries = [
      { id: "all", name: "Toutes les chaînes" },
      { id: "fav", name: "★ Favoris" },
      { id: "recent", name: "🕘 Récemment regardées" },
      ...groups.map((g) => ({ id: "grp:" + g.id, name: "▸ " + g.name, count: g.count })),
      ...cats,
    ];
    const filter = h("input", { class: "search flat", type: "search", placeholder: "Filtrer…", spellcheck: "false" });
    const list = h("div", { class: "catlist" });
    const draw = () => {
      const q = filter.value.trim().toLowerCase();
      list.replaceChildren(...entries.filter((c) => !q || c.name.toLowerCase().includes(q)).map((c) =>
        h("button", { class: "cat-row" + (c.id === guideCat.id ? " on" : ""), onClick: async () => {
          if (c.locked && !(await ensureUnlocked(api, toast, `« ${c.name} » est verrouillée`))) return;
          guideCat = { id: c.id, name: c.name };
          catBtn.querySelector(".tool-label").textContent = c.name;
          l.close();
          loadMore(true);
        } }, h("span", null, (c.locked ? "🔒 " : "") + c.name), c.count != null ? h("span", { class: "muted" }, c.count) : null)));
    };
    filter.addEventListener("input", draw);
    draw();
    const l = sheet({ title: "Guide — chaînes à afficher", content: h("div", null, filter, list) });
  }

  // ---------------------------------------------------------------- recherche (chaînes ou programmes)
  // note affichée sous la barre : recherche de chaîne en cours (le message du chargement du guide reste prioritaire)
  let loadNote = "";
  function statusNote() {
    if (chanQuery) {
      status.textContent = st.total ? `${st.total} chaîne${st.total > 1 ? "s" : ""} pour « ${chanQuery} » (toutes catégories)` : "";
      status.classList.toggle("hidden", !st.total);
    } else {
      status.textContent = loadNote;
      status.classList.toggle("hidden", !loadNote);
    }
  }

  function setMode(m) {
    searchMode = m;
    modeBtn.textContent = m === "chan" ? "Chaînes" : "Programmes";
    searchIn.placeholder = m === "chan" ? "Chercher une chaîne…" : "Chercher un programme…";
    results.classList.add("hidden");
    scroll.classList.remove("hidden");
    if (chanQuery) { chanQuery = ""; loadMore(true); }
    (m === "chan" ? searchChannels : searchPrograms)();
  }

  async function searchPrograms() {
    const q = searchIn.value.trim();
    if (q.length < 2) { results.classList.add("hidden"); scroll.classList.remove("hidden"); return; }
    try {
      const hits = await api.searchEpg(q, 80);
      scroll.classList.add("hidden");
      results.classList.remove("hidden");
      const t = nowS();
      results.replaceChildren(...(hits.length ? hits.map((x2) =>
        h("div", { class: "g-hit", tabindex: "0", onClick: () => progMenu({ id: x2.chan_id, name: x2.chan_name, logo: x2.logo, archive: x2.archive }, -1, { start: x2.start, end: x2.end, title: x2.title, desc: x2.desc }) },
          logo(x2.logo, x2.chan_name, "sq"),
          h("div", { class: "gh-main" },
            h("div", { class: "gh-title" }, x2.title),
            h("div", { class: "gh-sub" }, `${x2.chan_name} · ${fmtDay(x2.start)} ${fmtClock(x2.start)}–${fmtClock(x2.end)}`)),
          h("span", { class: "chip static" }, x2.start <= t && x2.end > t ? "En direct" : x2.end <= t ? (x2.archive ? "Replay" : "Passé") : "À venir"))) : [h("div", { class: "empty" }, h("p", null, "Aucun programme ne correspond."))]));
    } catch (e) {
      scroll.classList.add("hidden");
      results.classList.remove("hidden");
      results.replaceChildren(h("div", { class: "empty" }, h("p", null, errMsg(e))));
    }
  }

  function searchChannels() {
    const q = searchIn.value.trim();
    results.classList.add("hidden");
    scroll.classList.remove("hidden");
    if (q === chanQuery) return;
    chanQuery = q;
    loadMore(true).then(() => { scroll.scrollLeft = Math.max(0, x(nowS() - 25 * 60)); });
  }

  const runSearch = debounce(() => (searchMode === "chan" ? searchChannels() : searchPrograms()), 350);
  searchIn.addEventListener("input", runSearch);
  setMode(searchMode);

  init(false);
  return layer;
}
