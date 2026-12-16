import { h, icon } from "./util.js";

// Pile de "calques" (lecteur, fiches, feuilles) reliée à l'historique du WebView :
// le bouton Retour d'Android ferme le calque du dessus au lieu de quitter l'app.
// La fermeture par code (layer.close()) retire immédiatement le bon calque sans attendre
// l'événement asynchrone popstate, ce qui évite qu'un calque ouvert juste après
// (ex. Guide TV → fiche programme → « Regarder en direct ») ne soit détruit à sa place.
const stack = [];
let historyDepth = 0;
let pendingBack = false;
let syncTimer = 0;

function scheduleSync() {
  if (syncTimer) return;
  syncTimer = setTimeout(() => {
    syncTimer = 0;
    syncHistory();
  }, 0);
}

function syncHistory() {
  if (pendingBack) return;
  while (historyDepth < stack.length) {
    historyDepth++;
    history.pushState({ layer: historyDepth }, "");
  }
  if (historyDepth > stack.length) {
    pendingBack = true;
    history.back();
  }
}

export function openLayer(cleanup) {
  const layer = {
    closed: false,
    cleanup,
    close() {
      if (layer.closed) return;
      layer.closed = true;
      const i = stack.lastIndexOf(layer);
      if (i >= 0) stack.splice(i, 1);
      layer.cleanup();
      scheduleSync();
    },
  };
  stack.push(layer);
  scheduleSync();
  return layer;
}

window.addEventListener("popstate", () => {
  if (historyDepth > 0) historyDepth--;
  if (pendingBack) {
    pendingBack = false;
    syncHistory();
    return;
  }
  const l = stack.pop();
  if (l && !l.closed) {
    l.closed = true;
    l.cleanup();
  }
  syncHistory();
});

/** Feuille modale en bas d'écran (compatible plein écran et touche Échap). */
export function sheet({ title, content, onClose }) {
  const back = h("div", { class: "sheet-back" });
  const panel = h(
    "div",
    { class: "sheet" },
    h("div", { class: "sheet-head" }, h("div", { class: "sheet-title" }, title || ""), h("button", { class: "icon-btn", onClick: () => layer.close() }, icon("close", 20))),
    h("div", { class: "sheet-body" }, content)
  );
  back.append(panel);
  back.addEventListener("click", (e) => {
    e.stopPropagation();
    if (e.target === back) layer.close();
  });
  const mountHost = () => {
    const host = document.fullscreenElement || document.body;
    if (back.parentNode !== host) host.append(back);
  };
  mountHost();
  const onFs = () => { if (back.isConnected) mountHost(); };
  const onEsc = (e) => {
    if (e.key !== "Escape") return;
    const sheets = document.querySelectorAll(".sheet-back");
    if (sheets[sheets.length - 1] === back) {
      e.preventDefault();
      e.stopPropagation();
      layer.close();
    }
  };
  document.addEventListener("fullscreenchange", onFs);
  document.addEventListener("keydown", onEsc, true);
  requestAnimationFrame(() => back.classList.add("open"));
  if (document.body.classList.contains("kbd")) setTimeout(() => (back.querySelector(".cat-row.on, .cat-row, .chip.on, .chip, input") || back.querySelector("button"))?.focus(), 80);
  const layer = openLayer(() => {
    document.removeEventListener("fullscreenchange", onFs);
    document.removeEventListener("keydown", onEsc, true);
    back.classList.remove("open");
    setTimeout(() => back.remove(), 200);
    onClose && onClose();
  });
  return layer;
}
