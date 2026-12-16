import { api } from "../api.js";
import { h, icon, logo, toast, errMsg, debounce, fmtClock } from "../util.js";
import { VList } from "../vlist.js";
import { sheet } from "../nav.js";
import { openPlayer } from "../player.js";
import { openDetail } from "./detail.js";
import { createMini } from "../miniplayer.js";
import { itemMenu } from "../itemmenu.js";
import { onLongPress } from "../longpress.js";
import { askConfirm, askText, ensureUnlocked, actionSheet } from "../dialogs.js";

const persisted = {}; // état conservé par onglet
/** À appeler au changement de profil : catégories et filtres ne sont plus valables. */
export function resetBrowse() {
  for (const k of Object.keys(persisted)) delete persisted[k];
}

const TITLES = { live: "Chaînes", vod: "Films", series: "Séries" };

export function createBrowse(kind, app) {
  const st = (persisted[kind] ||= { cat: "all", catName: "Tout", query: "", sort: null });
  const isLive = kind === "live";

  const catBtn = h("button", { class: "tool grow", onClick: pickCategory }, h("span", { class: "tool-label" }, st.catName), h("span", { class: "tool-count" }), icon("chevron", 16));
  const sortBtn = h("button", { class: "tool icon", title: "Trier", onClick: pickSort }, icon("sort", 18));
  const guideBtn = isLive ? h("button", { class: "tool icon", title: "Guide TV", onClick: () => app.openGuide() }, icon("guide", 18)) : null;
  const search = h("input", { class: "search", type: "search", placeholder: "Rechercher…", value: st.query, autocomplete: "off", spellcheck: "false" });
  const searchWrap = h("div", { class: "search-wrap" }, icon("search", 18), search);
  const scroller = h("div", { class: "scroller" });
  const empty = h("div", { class: "empty hidden" });
  const listwrap = h("div", { class: "listwrap" }, scroller, empty);
  const preview = isLive ? makePreview() : null;
  const el = h("div", { class: "browse" }, h("div", { class: "toolbar" }, searchWrap, h("div", { class: "toolrow" }, catBtn, guideBtn, sortBtn)), isLive ? h("div", { class: "split" }, listwrap, preview.el) : listwrap);

  const setTotal = (n) => {
    catBtn.querySelector(".tool-count").textContent = n.toLocaleString("fr-FR");
    empty.classList.toggle("hidden", n > 0);
    if (!n) empty.replaceChildren(h("p", null, st.query ? "Aucun résultat." : st.cat === "fav" ? "Pas encore de favoris : touche le cœur sur un élément." : st.cat === "recent" && isLive ? "Aucune chaîne regardée récemment." : st.cat.startsWith("grp:") ? "Ce groupe est vide : fais un appui long sur un élément pour l'y ajouter." : "Rien à afficher ici."));
  };

  const fetchPage = (offset, limit) => api.getItems({ kind, cat: st.cat, query: st.query, sort: st.sort, offset, limit });

  const toggleFav = async (item, idx, e) => {
    e.stopPropagation();
    try {
      item.fav = await api.toggleFavorite(kind, item.id);
      vl.refreshItem(idx);
      toast(item.fav ? "Ajouté aux favoris" : "Retiré des favoris", 1200);
      if (st.cat === "fav" && !item.fav) vl.reset(true);
    } catch (err) { toast(errMsg(err)); }
  };

  const heart = (item, idx, cls = "") =>
    h("button", { class: "heart " + cls + (item.fav ? " on" : ""), onClick: (e) => toggleFav(item, idx, e) }, icon("heart", 18));

  const menu = (item) => itemMenu(item, kind, () => vl.reset(true));

  const liveRow = (item, idx) => {
    const row = h("div", { class: "live-row", tabindex: "0", "data-idx": idx, onClick: () => play(item, idx) },
      logo(item.logo, item.name, "sq"),
      h("div", { class: "lr-main" }, h("div", { class: "lr-name" }, item.name), h("div", { class: "lr-sub" }, "N° " + (item.num ?? idx + 1))),
      heart(item, idx),
      h("button", { class: "heart", title: "Plus d'actions", onClick: (e) => { e.stopPropagation(); menu(item); } }, icon("more", 18)));
    onLongPress(row, () => menu(item));
    return row;
  };

  const poster = (item, idx) => {
    const node = h("div", { class: "poster", tabindex: "0", onClick: () => openDetail(item, app) },
      h("div", { class: "poster-img" },
        logo(item.logo, item.name, "pimg"),
        Number(item.rating) > 0 ? h("span", { class: "badge" }, "★ " + Number(item.rating).toFixed(1)) : null,
        heart(item, idx, "corner")),
      h("div", { class: "poster-title" }, item.name));
    onLongPress(node, () => menu(item));
    return node;
  };

  const play = (item, idx) =>
    openPlayer({
      kind: "live", id: item.id, title: item.name, logo: item.logo, ext: item.ext, archive: item.archive,
      ctx: { kind: "live", cat: st.cat, query: st.query, sort: st.sort, index: idx, total: vl.total },
    });

  const vl = new VList({
    el: scroller,
    mode: isLive ? "rows" : "grid",
    rowH: 68,
    gridFn: (w) => {
      const wide = document.documentElement.dataset.layout === "wide";
      const cols = Math.max(3, Math.floor(w / (wide ? 172 : 124)));
      const colW = w / cols;
      return { cols, rowH: Math.round((colW - 12) * 1.5 + 50) };
    },
    fetch: fetchPage,
    render: isLive ? liveRow : poster,
    skeleton: () => h("div", { class: isLive ? "skel-row" : "skel-card" }),
    onTotal: setTotal,
  });
  vl.onError = (e) => { empty.classList.remove("hidden"); empty.replaceChildren(h("p", null, errMsg(e))); };

  if (preview) {
    const onRow = (e) => {
      const r = e.target.closest?.(".live-row");
      if (r) preview.show(vl.itemAt(+r.dataset.idx));
    };
    scroller.addEventListener("focusin", onRow);
    scroller.addEventListener("mouseover", onRow);
  }

  search.addEventListener("input", debounce(() => {
    st.query = search.value;
    vl.reset();
  }, 220));

  function makePreview() {
    const box = h("div", { class: "preview with-mini" });
    const mini = createMini();
    const info = h("div", { class: "pv-info" });
    box.append(mini.el, info);
    const idle = () => info.replaceChildren(h("div", { class: "pv-name" }, "Chaînes en direct"), h("div", { class: "pv-hint" }, "Sélectionne une chaîne : l'aperçu démarre, puis OK ou clic pour regarder en plein écran."));
    let timer, vtimer, seq = 0;
    idle();
    // l'aperçu vidéo suit la chaîne sélectionnée (sauf si désactivé dans les réglages)
    const preview = async (item) => {
      let on = true;
      try { on = (await api.getSettings()).live_preview !== false; } catch {}
      box.classList.toggle("with-mini", on);
      if (on) mini.play(item); else mini.stop(true);
    };
    return {
      el: box,
      stop: () => mini.stop(),
      destroy: () => { clearTimeout(timer); clearTimeout(vtimer); mini.destroy(); },
      show(item) {
        if (!item) return;
        if (mini.item && mini.item.id === item.id) return; // déjà sélectionnée
        clearTimeout(timer);
        clearTimeout(vtimer);
        vtimer = setTimeout(() => preview(item), 900); // on laisse passer les défilements rapides
        timer = setTimeout(async () => {
          const my = ++seq;
          const now = h("div", { class: "pv-now" });
          info.replaceChildren(logo(item.logo, item.name, "sq pv-logo"), h("div", { class: "pv-name" }, item.name), now, h("div", { class: "pv-hint" }, "OK ou clic : plein écran · OK maintenu : options"));
          try {
            const list = await api.getEpg(item.id);
            if (my !== seq) return;
            const t = Date.now() / 1000;
            const cur = list.find((e) => e.start <= t && e.end > t);
            const next = list.find((e) => e.start >= (cur ? cur.end : t));
            if (cur) now.append(h("div", { class: "pv-tag" }, "En ce moment"), h("div", { class: "pv-title" }, cur.title), h("div", { class: "pv-time" }, fmtClock(cur.start) + " – " + fmtClock(cur.end)),
              h("div", { class: "pv-bar" }, h("i", { style: { width: Math.min(100, ((t - cur.start) / (cur.end - cur.start)) * 100) + "%" } })), cur.description ? h("div", { class: "pv-desc" }, cur.description) : null);
            if (next) now.append(h("div", { class: "pv-now" }, h("div", { class: "pv-tag" }, "Ensuite"), h("div", { class: "pv-title" }, next.title), h("div", { class: "pv-time" }, fmtClock(next.start) + " – " + fmtClock(next.end))));
          } catch { /* pas de guide pour cette chaîne */ }
        }, 300);
      },
    };
  }

  // ------------------------------------------------------------------ catégories, groupes
  async function pickCategory() {
    let cats, groups;
    try { [cats, groups] = await Promise.all([api.getCategories(kind), api.listGroups(kind)]); } catch (e) { return toast(errMsg(e)); }
    const filter = h("input", { class: "search flat", type: "search", placeholder: "Filtrer les catégories…", spellcheck: "false" });
    const list = h("div", { class: "catlist" });
    let layer;

    const reload = async () => {
      try { [cats, groups] = await Promise.all([api.getCategories(kind), api.listGroups(kind)]); } catch (e) { toast(errMsg(e)); }
      draw();
    };

    const choose = async (c) => {
      if (c.locked && !(await ensureUnlocked(api, toast, `« ${c.name} » est verrouillée`))) return;
      st.cat = c.id;
      st.catName = c.name;
      catBtn.querySelector(".tool-label").textContent = c.name;
      vl.reset();
      layer.close();
    };

    const flag = async (c, f, on) => {
      try {
        if (f === "lock" && !on && !(await ensureUnlocked(api, toast, "Code requis pour retirer un verrou"))) return;
        await api.setCatFlag(kind, c.id, f, on);
        if (f === "hide" && st.cat === c.id) { st.cat = "all"; st.catName = "Tout"; catBtn.querySelector(".tool-label").textContent = "Tout"; vl.reset(); }
        toast(f === "hide" ? "Catégorie masquée (restauration dans Réglages)" : f === "lock" ? (on ? "Catégorie verrouillée" : "Verrou retiré") : on ? "Épinglée en haut" : "Désépinglée", 1600);
        reload();
      } catch (e) { toast(errMsg(e), 4500); }
    };

    const catMenu = (c) =>
      actionSheet(c.name, [
        [c.pinned ? "Désépingler" : "Épingler en haut de la liste", () => flag(c, "pin", !c.pinned)],
        [c.locked && !c.auto_locked ? "Retirer le verrou" : c.auto_locked ? null : "Verrouiller avec le code PIN", c.auto_locked ? null : () => flag(c, "lock", !(c.locked && !c.auto_locked))],
        ["Masquer cette catégorie", () => flag(c, "hide", true), { danger: true }],
      ].filter((x) => x[0]));

    const groupMenu = (g) =>
      actionSheet(g.name, [
        ["Renommer", async () => {
          const n = await askText({ title: "Renommer le groupe", value: g.name, ok: "Enregistrer" });
          if (n) { await api.renameGroup(g.id, n); reload(); }
        }],
        ["Supprimer le groupe", async () => {
          if (!(await askConfirm({ title: "Supprimer le groupe", label: `Supprimer le groupe « ${g.name} » ? (les éléments ne sont pas supprimés)`, ok: "Supprimer", danger: true }))) return;
          await api.deleteGroup(g.id);
          if (st.cat === "grp:" + g.id) { st.cat = "all"; st.catName = "Tout"; catBtn.querySelector(".tool-label").textContent = "Tout"; vl.reset(); }
          reload();
        }, { danger: true }],
      ]);

    const rowOf = (c, { menuFn, prefix = "" } = {}) => {
      const r = h("div", { class: "cat-row" + (c.id === st.cat ? " on" : ""), tabindex: "0", role: "button", onClick: () => choose(c) },
        h("span", null, prefix + (c.pinned ? "📌 " : "") + (c.locked ? "🔒 " : "") + c.name),
        h("span", { class: "cat-right" }, c.count != null ? h("span", { class: "muted" }, c.count) : null,
          menuFn ? h("button", { class: "icon-btn sm", title: "Options", onClick: (e) => { e.stopPropagation(); menuFn(); } }, icon("more", 16)) : null));
      if (menuFn) onLongPress(r, menuFn);
      return r;
    };

    function draw() {
      const q = filter.value.trim().toLowerCase();
      const match = (c) => !q || c.name.toLowerCase().includes(q);
      const base = [
        { id: "all", name: "Tout" },
        { id: "fav", name: "★ Favoris" },
        isLive ? { id: "recent", name: "🕘 Récemment regardées" } : { id: "recent", name: "Récemment ajoutés" },
      ].filter(match);
      const gl = groups.map((g) => ({ id: "grp:" + g.id, name: g.name, count: g.count, _g: g })).filter(match);
      const cl = cats.filter(match);
      list.replaceChildren(
        ...base.map((c) => rowOf(c)),
        h("div", { class: "menu-sec" }, "Mes groupes"),
        ...gl.map((c) => rowOf(c, { menuFn: () => groupMenu(c._g), prefix: "▸ " })),
        !q ? h("button", { class: "cat-row", onClick: async () => {
          const n = await askText({ title: "Nouveau groupe", label: "Ajoute ensuite des éléments avec un appui long.", placeholder: "Nom du groupe", ok: "Créer" });
          if (n) { try { await api.createGroup(n); reload(); } catch (e) { toast(errMsg(e)); } }
        } }, h("span", null, "＋ Nouveau groupe…")) : null,
        cl.length ? h("div", { class: "menu-sec" }, "Catégories du fournisseur") : null,
        ...cl.map((c) => rowOf(c, { menuFn: () => catMenu(c) })));
    }
    filter.addEventListener("input", draw);
    draw();
    layer = sheet({ title: TITLES[kind] + " — catégories", content: h("div", null, filter, list, h("p", { class: "muted small pad" }, "Appui long (ou OK maintenu) sur une catégorie ou un groupe : épingler, masquer, verrouiller, renommer.")) });
  }

  function pickSort() {
    const opts = isLive
      ? [["Ordre du fournisseur", null], ["A → Z", "name"]]
      : [["Ordre du fournisseur", null], ["Ajouts récents", "added"], ["Mieux notés", "rating"], ["A → Z", "name"]];
    const body = h("div", { class: "catlist" }, opts.map(([label, v]) =>
      h("button", { class: "cat-row" + (st.sort === v ? " on" : ""), onClick: () => { st.sort = v; vl.reset(); layer.close(); } }, label)));
    const layer = sheet({ title: "Trier", content: body });
  }

  return {
    el,
    kind,
    mount() { vl.reset(); },
    destroy() { vl.destroy(); preview?.destroy(); },
    refresh() { vl.reset(true); },
  };
}
