/**
 * Appui long : doigt maintenu, clic droit, OK maintenu / touche Menu à la télécommande
 * (ces deux derniers sont convertis en évènement « longpress » par focus.js).
 */
export function onLongPress(el, fn, ms = 550) {
  let timer = 0;
  let fired = false;
  let sx = 0;
  let sy = 0;
  const clear = () => clearTimeout(timer);
  el.addEventListener("pointerdown", (e) => {
    if (e.button || e.pointerType === "mouse") return; // à la souris : clic droit
    fired = false;
    sx = e.clientX;
    sy = e.clientY;
    clear();
    timer = setTimeout(() => { fired = true; fn(e); }, ms);
  });
  el.addEventListener("pointermove", (e) => {
    if (Math.abs(e.clientX - sx) > 10 || Math.abs(e.clientY - sy) > 10) clear();
  });
  ["pointerup", "pointercancel", "pointerleave"].forEach((t) => el.addEventListener(t, clear));
  // le clic qui suit un appui long ne doit pas ouvrir l'élément
  el.addEventListener("click", (e) => {
    if (fired) { e.stopImmediatePropagation(); e.preventDefault(); fired = false; }
  }, true);
  el.addEventListener("contextmenu", (e) => { e.preventDefault(); fn(e); });
  el.addEventListener("longpress", (e) => { e.stopPropagation(); fn(e); });
}
