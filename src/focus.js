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

/** Écart entre deux intervalles (0 s'ils se chevauchent) : un élément large reste « aligné » avec tout ce qui le recoupe. */
const gap = (a1, a2, b1, b2) => Math.max(0, Math.max(a1, b1) - Math.min(a2, b2));

/** Plus proche conteneur défilant verticalement (fiches, réglages, feuilles…). */
function scroller(el) {
  for (let e = el?.parentElement; e && e !== document.body; e = e.parentElement) {
    if (e.classList.contains("vl")) return null; // les listes virtualisées gèrent leur défilement
    const oy = getComputedStyle(e).overflowY;
    if ((oy === "auto" || oy === "scroll") && e.scrollHeight > e.clientHeight + 4) return e;
  }
  return null;
}

/** Si le focus est sur un bouton flottant (retour…), le contenu défilant de la zone. */
function mainScroller(root) {
  let best = null;
  for (const e of root.querySelectorAll("*")) {
    if (e.classList.contains("vl") || e.scrollHeight <= e.clientHeight + 4) continue;
    const oy = getComputedStyle(e).overflowY;
    if ((oy === "auto" || oy === "scroll") && (!best || e.clientHeight > best.clientHeight)) best = e;
  }
  return best;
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
    if (dir === "right") { if (r.left < a.right - 4 && ex <= cx) continue; main = Math.max(0, r.left - a.right); cross = gap(a.top, a.bottom, r.top, r.bottom) * 2.2 + Math.abs(ey - cy) * 0.3; }
    else if (dir === "left") { if (r.right > a.left + 4 && ex >= cx) continue; main = Math.max(0, a.left - r.right); cross = gap(a.top, a.bottom, r.top, r.bottom) * 2.2 + Math.abs(ey - cy) * 0.3; }
    else if (dir === "down") { if (r.top < a.bottom - 4 && ey <= cy) continue; main = Math.max(0, r.top - a.bottom); cross = gap(a.left, a.right, r.left, r.right) * 2.2 + Math.abs(ex - cx) * 0.3; }
    else { if (r.bottom > a.top + 4 && ey >= cy) continue; main = Math.max(0, a.top - r.bottom); cross = gap(a.left, a.right, r.left, r.right) * 2.2 + Math.abs(ex - cx) * 0.3; }
    // les éléments hors écran sont pénalisés pour préférer ce qui est visible
    const score = main + cross + (inViewport(r) ? 0 : 400);
    if (score < bestScore) { bestScore = score; best = el; }
  }
  if (!best) {
    // plus rien à focaliser dans cette direction : on fait défiler le contenu (texte, affiche, titre…)
    let sc = (dir === "up" || dir === "down") && (scroller(active) || mainScroller(root));
    if (sc) {
      const d = (dir === "up" ? -1 : 1) * Math.round(sc.clientHeight * (page ? 0.9 : 0.6));
      const before = sc.scrollTop;
      sc.scrollTop = before + d;
      if (sc.scrollTop !== before) return true;
    }
    return false;
  }
  focusEl(best);
  return true;
}

export function focusEl(el) {
  // à la télécommande, arriver sur un champ texte ne doit pas ouvrir le clavier (il masquerait la page) :
  // le champ est en lecture seule jusqu'à OK
  if (isText(el) && !el.readOnly) {
    el.readOnly = true;
    el._dpadRo = true;
    el.addEventListener("blur", () => { if (el._dpadRo) { el.readOnly = false; el._dpadRo = false; } }, { once: true });
  }
  el.focus({ preventScroll: true });
  el.scrollIntoView({ block: "nearest", inline: "nearest", behavior: "auto" });
  // garde du contexte visible autour de l'élément (ce qui précède / suit), sinon on ne peut jamais lire le reste de la page
  const sc = scroller(el);
  if (sc) {
    const sr = sc.getBoundingClientRect(), r = el.getBoundingClientRect(), m = sc.clientHeight * 0.3;
    if (r.height < sc.clientHeight * 0.6) {
      if (r.top < sr.top + m) sc.scrollTop -= sr.top + m - r.top;
      else if (r.bottom > sr.bottom - m) sc.scrollTop += r.bottom - (sr.bottom - m);
    }
  }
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
  window.addEventListener("pointerdown", (e) => {
    setKbd(false);
    const t = e.target;
    if (t?._dpadRo) { t.readOnly = false; t._dpadRo = false; }
  }, true);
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
    } else if (e.key === "Enter" && t?._dpadRo) {
      // OK sur un champ texte : on l'ouvre à la saisie (clavier)
      e.preventDefault();
      t._dpadRo = false;
      t.readOnly = false;
      t.blur();
      setTimeout(() => t.focus(), 60);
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
