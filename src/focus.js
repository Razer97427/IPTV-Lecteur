// Navigation à la télécommande / clavier : le focus se déplace vers l'élément le plus proche
// dans la direction demandée. Fonctionne avec les calques (lecteur, fiches, feuilles).
const FOCUSABLE = 'button:not([disabled]), [tabindex]:not([tabindex="-1"]), input:not([disabled]), select:not([disabled]), summary, a[href]';
const ARROWS = { ArrowUp: "up", ArrowDown: "down", ArrowLeft: "left", ArrowRight: "right" };
// touches de saut : PageUp / PageDown et CH+ / CH− de la télécommande font défiler d'une page
const PAGES = { PageUp: "up", PageDown: "down", ChannelUp: "up", ChannelDown: "down" };

const isText = (el) => el && (el.tagName === "TEXTAREA" || (el.tagName === "INPUT" && !["range", "checkbox", "button"].includes(el.type)));
const isRange = (el) => el && el.tagName === "INPUT" && el.type === "range";

/** Zone dans laquelle le focus est confiné : le calque le plus haut ouvert. */
function scopeEl() {
  const sheets = document.querySelectorAll(".sheet-back");
  if (sheets.length) return sheets[sheets.length - 1];
  const layers = [...document.body.children].filter((e) => e.matches?.(".player, .sheet-back, .detail, .overlay, .dialog, .guide, .gsearch"));
  return layers[layers.length - 1] || document.getElementById("app");
}

function visible(el) {
  const r = el.getBoundingClientRect();
  if (r.width < 2 || r.height < 2) return false;
  const cs = getComputedStyle(el);
  return cs.visibility !== "hidden" && cs.display !== "none";
}

function inViewport(r) {
  return r.bottom > 0 && r.top < innerHeight && r.right > 0 && r.left < innerWidth;
}

export function moveFocus(dir, root = scopeEl(), n = 1, page = false) {
  const active = document.activeElement && root.contains(document.activeElement) ? document.activeElement : null;
  const all = [...root.querySelectorAll(FOCUSABLE)].filter((el) => el !== active && visible(el) && !el.closest(".hidden, [inert]"));
  if (!all.length) return false;
  if (!active) {
    // premier focus : l'élément visible le plus en haut à gauche
    const vis = all.filter((el) => inViewport(el.getBoundingClientRect()));
    const pool = vis.length ? vis : all;
    pool.sort((a, b) => {
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      return ra.top - rb.top || ra.left - rb.left;
    });
    focusEl(pool[0]);
    return true;
  }
  // liste virtualisée (chaînes, films, séries) : on navigue par index, les voisins ne sont pas tous dans le DOM
  const vl = active.closest?.(".vl")?._vl;
  if (vl && vl.step(active, dir, page ? vl.pageRows() : n)) return true;
  const a = active.getBoundingClientRect();
  const cx = a.left + a.width / 2, cy = a.top + a.height / 2;
  let best = null, bestScore = Infinity;
  for (const el of all) {
    const r = el.getBoundingClientRect();
    const ex = r.left + r.width / 2, ey = r.top + r.height / 2;
    let main, cross;
    if (dir === "right") { if (r.left < a.right - 4 && ex <= cx) continue; main = Math.max(0, r.left - a.right); cross = Math.abs(ey - cy); }
    else if (dir === "left") { if (r.right > a.left + 4 && ex >= cx) continue; main = Math.max(0, a.left - r.right); cross = Math.abs(ey - cy); }
    else if (dir === "down") { if (r.top < a.bottom - 4 && ey <= cy) continue; main = Math.max(0, r.top - a.bottom); cross = Math.abs(ex - cx); }
    else { if (r.bottom > a.top + 4 && ey >= cy) continue; main = Math.max(0, a.top - r.bottom); cross = Math.abs(ex - cx); }
    // les éléments hors écran sont pénalisés pour préférer ce qui est visible
    const score = main + cross * 2.2 + (inViewport(r) ? 0 : 400);
    if (score < bestScore) { bestScore = score; best = el; }
  }
  if (!best) return false;
  focusEl(best);
  return true;
}

export function focusEl(el) {
  el.focus({ preventScroll: true });
  el.scrollIntoView({ block: "nearest", inline: "nearest", behavior: "auto" });
}

/** Place le focus sur le premier élément utile d'une zone (ex. à l'ouverture d'une fiche). */
export function focusFirst(root, selector) {
  setTimeout(() => {
    const el = (selector && root.querySelector(selector)) || root.querySelector(FOCUSABLE);
    if (el && document.body.classList.contains("kbd")) focusEl(el);
  }, 60);
}

let hold = null; // OK maintenu sur un élément
let rep = 0; // nombre de répétitions d'une flèche maintenue : le défilement accélère

export function initFocus() {
  const setKbd = (on) => document.body.classList.toggle("kbd", on);
  window.addEventListener("pointerdown", () => setKbd(false), true);
  window.addEventListener("keydown", (e) => {
    const page = PAGES[e.key];
    const dir = ARROWS[e.key] || page;
    const t = e.target;
    if (dir) {
      if (e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey) return;
      if (isText(t) && (dir === "left" || dir === "right")) return; // curseur dans le champ
      if (isRange(t) && (dir === "left" || dir === "right")) { setKbd(true); return; } // le curseur bouge nativement
      if (t.tagName === "SELECT") return;
      // lecteur sans interface visible : c'est le lecteur qui interprète les flèches (zapping, avance)
      if (document.querySelector(".player:not(.ui), .player.epg-open")) return;
      setKbd(true);
      rep = e.repeat ? rep + 1 : 0;
      // flèche maintenue : 1 ligne, puis 3, puis 6 par appui
      const n = !e.repeat || dir === "left" || dir === "right" ? 1 : rep < 4 ? 1 : rep < 12 ? 3 : 6;
      if (moveFocus(dir, undefined, n, Boolean(page))) e.preventDefault();
    } else if (e.key === "Enter" || e.key === " ") {
      setKbd(true);
      // les éléments non-boutons (cartes, lignes) se déclenchent aussi avec OK ; OK maintenu = appui long
      if (t && t !== document.body && !isText(t) && !/^(BUTTON|INPUT|SELECT|SUMMARY|A|TEXTAREA)$/.test(t.tagName) && t.hasAttribute("tabindex")) {
        e.preventDefault();
        if (!e.repeat) hold = { el: t, at: Date.now(), fired: false };
        else if (hold && hold.el === t && !hold.fired && Date.now() - hold.at > 550) {
          hold.fired = true;
          t.dispatchEvent(new CustomEvent("longpress", { bubbles: true }));
        }
      }
    } else if (e.key === "ContextMenu" || e.key === "F10") {
      // touche Menu de la télécommande
      if (t && t !== document.body && t.hasAttribute?.("tabindex")) {
        setKbd(true);
        e.preventDefault();
        t.dispatchEvent(new CustomEvent("longpress", { bubbles: true }));
      }
    } else if (e.key === "Tab") setKbd(true);
  }, true);
  window.addEventListener("keyup", (e) => {
    if (ARROWS[e.key] || PAGES[e.key]) rep = 0;
    if ((e.key === "Enter" || e.key === " ") && hold) {
      const hd = hold;
      hold = null;
      if (!hd.fired && hd.el.isConnected) hd.el.click();
    }
  }, true);
}
