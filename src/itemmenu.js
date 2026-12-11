import { api } from "./api.js";
import { h, icon, toast, errMsg } from "./util.js";
import { sheet } from "./nav.js";
import { askText } from "./dialogs.js";

const LABEL = { live: "cette chaîne", vod: "ce film", series: "cette série" };

/**
 * Menu d'un élément (appui long) : favoris, groupes personnalisés, masquer.
 * @param {object} item  élément du catalogue ({id,name,fav,...})
 * @param {string} kind  live | vod | series
 * @param {() => void} onChange  rappelé après une modification (rafraîchit la liste)
 */
export async function itemMenu(item, kind, onChange) {
  const body = h("div", { class: "catlist" });
  const layer = sheet({ title: item.name, content: body });
  let groups = [];
  let inGroups = new Set();
  try {
    [groups, inGroups] = await Promise.all([api.listGroups(kind), api.groupsOf(kind, item.id).then((a) => new Set(a))]);
  } catch (e) {
    toast(errMsg(e));
  }

  const done = (msg) => { if (msg) toast(msg, 1400); onChange && onChange(); };
  const draw = () => {
    body.replaceChildren(
      h("button", { class: "cat-row", onClick: async () => {
        item.fav = await api.toggleFavorite(kind, item.id);
        layer.close();
        done(item.fav ? "Ajouté aux favoris" : "Retiré des favoris");
      } }, h("span", null, item.fav ? "★ Retirer des favoris" : "☆ Ajouter aux favoris")),
      h("div", { class: "menu-sec" }, "Mes groupes"),
      ...groups.map((g) =>
        h("button", { class: "cat-row" + (inGroups.has(g.id) ? " on" : ""), onClick: async () => {
          const now = await api.toggleInGroup(g.id, kind, item.id);
          now ? inGroups.add(g.id) : inGroups.delete(g.id);
          toast(now ? `Ajouté à « ${g.name} »` : `Retiré de « ${g.name} »`, 1400);
          draw();
          onChange && onChange();
        } }, h("span", null, (inGroups.has(g.id) ? "✓ " : "") + g.name))),
      h("button", { class: "cat-row", onClick: async () => {
        layer.close();
        const name = await askText({ title: "Nouveau groupe", label: "Un groupe est une liste personnelle (ex. Sport, Enfants, Soirée film).", placeholder: "Nom du groupe", ok: "Créer" });
        if (!name) return;
        try {
          const g = await api.createGroup(name);
          await api.toggleInGroup(g.id, kind, item.id);
          done(`Ajouté au groupe « ${g.name} »`);
        } catch (e) { toast(errMsg(e)); }
      } }, h("span", null, icon("plus", 16), " Nouveau groupe…")),
      h("div", { class: "menu-sec" }, "Affichage"),
      h("button", { class: "cat-row danger", onClick: async () => {
        layer.close();
        await api.setItemHidden(kind, item.id, true);
        done(`« ${item.name} » masqué (à restaurer dans Réglages → Éléments masqués)`);
      } }, h("span", null, `Masquer ${LABEL[kind] || "cet élément"}`)));
  };
  draw();
}
