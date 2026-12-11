import { h, icon } from "./util.js";

// Pile de "calques" (lecteur, fiches, feuilles) reliée à l'historique du WebView :
// le bouton Retour d'Android ferme le calque du dessus au lieu de quitter l'app.
const stack = [];

export function openLayer(cleanup) {
  history.pushState({ layer: stack.length + 1 }, "");
  const layer = {
    closed: false,
    cleanup,
    close() {
      if (layer.closed) return;
      history.back();
    },
  };
  stack.push(layer);
  return layer;
}

window.addEventListener("popstate", () => {
  const l = stack.pop();
  if (l && !l.closed) {
    l.closed = true;
    l.cleanup();
  }
});

/** Feuille modale en bas d'écran. */
export function sheet({ title, content, onClose }) {
  const back = h("div", { class: "sheet-back" });
  const panel = h(
    "div",
    { class: "sheet" },
    h("div", { class: "sheet-head" }, h("div", { class: "sheet-title" }, title || ""), h("button", { class: "icon-btn", onClick: () => layer.close() }, icon("close", 20))),
    h("div", { class: "sheet-body" }, content)
  );
  back.append(panel);
  back.addEventListener("click", (e) => e.target === back && layer.close());
  document.body.append(back);
  requestAnimationFrame(() => back.classList.add("open"));
  if (document.body.classList.contains("kbd")) setTimeout(() => (back.querySelector(".cat-row.on, .cat-row, .chip.on, .chip, input") || back.querySelector("button"))?.focus(), 80);
  const layer = openLayer(() => {
    back.classList.remove("open");
    setTimeout(() => back.remove(), 200);
    onClose && onClose();
  });
  return layer;
}
