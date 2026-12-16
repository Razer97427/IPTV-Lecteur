import { h } from "./util.js";
import { sheet } from "./nav.js";

/** Saisie de texte dans une feuille modale → Promise<string | null> (null = annulé). */
export function askText({ title, label = "", value = "", placeholder = "", ok = "OK", type = "text" }) {
  return new Promise((resolve) => {
    let done = false;
    const finish = (v) => {
      if (done) return;
      done = true;
      resolve(v);
      layer.close();
    };
    const input = h("input", {
      class: "search flat", type, value, placeholder, spellcheck: "false", autocomplete: "off", autocapitalize: "sentences",
      onKeydown: (e) => { if (e.key === "Enter") { e.preventDefault(); finish(input.value.trim()); } },
    });
    const body = h("div", { class: "ask" },
      label ? h("p", { class: "muted small" }, label) : null,
      input,
      h("div", { class: "row wrap" },
        h("button", { class: "btn", onClick: () => finish(input.value.trim()) }, ok),
        h("button", { class: "btn ghost", onClick: () => finish(null) }, "Annuler")));
    const layer = sheet({ title, content: body, onClose: () => { if (!done) { done = true; resolve(null); } } });
    setTimeout(() => input.focus(), 140);
  });
}

/** Clavier numérique à l'écran (utilisable au doigt, à la télécommande et au clavier) → Promise<string | null>. */
export function askPin({ title = "Code PIN", label = "" } = {}) {
  return new Promise((resolve) => {
    let val = "";
    let done = false;
    const dots = h("div", { class: "pin-dots" });
    const draw = () => dots.replaceChildren(...Array.from({ length: Math.max(4, val.length) }, (_, i) => h("i", { class: i < val.length ? "on" : "" })));
    const add = (d) => { if (val.length < 8) { val += d; draw(); } };
    const back = () => { val = val.slice(0, -1); draw(); };
    const submit = () => { if (val.length >= 4) finish(val); };
    const finish = (v) => {
      if (done) return;
      done = true;
      document.removeEventListener("keydown", onKey, true);
      resolve(v);
      layer.close();
    };
    const key = (lbl, fn, cls = "") => h("button", { class: "pin-key " + cls, onClick: fn }, lbl);
    const pad = h("div", { class: "pin-pad" },
      ...[1, 2, 3, 4, 5, 6, 7, 8, 9].map((n) => key(String(n), () => add(String(n)))),
      key("⌫", back, "alt"), key("0", () => add("0")), key("OK", submit, "ok"));
    const onKey = (e) => {
      if (/^[0-9]$/.test(e.key)) { add(e.key); e.preventDefault(); e.stopPropagation(); }
      else if (e.key === "Backspace") { back(); e.preventDefault(); e.stopPropagation(); }
      else if (e.key === "Enter" && val.length >= 4 && !e.target.classList?.contains("pin-key")) { e.preventDefault(); submit(); }
    };
    document.addEventListener("keydown", onKey, true);
    draw();
    const body = h("div", { class: "pin" }, label ? h("p", { class: "muted small center" }, label) : null, dots, pad);
    const layer = sheet({ title, content: body, onClose: () => { if (!done) { done = true; document.removeEventListener("keydown", onKey, true); resolve(null); } } });
    if (document.body.classList.contains("kbd")) setTimeout(() => pad.querySelector(".pin-key")?.focus(), 120);
  });
}

/** Demande le code si le contenu protégé n'est pas déjà déverrouillé. Renvoie true si on peut continuer. */
export async function ensureUnlocked(api, toast, label = "Saisis ton code PIN") {
  const ps = await api.pinStatus();
  if (!ps.set || ps.unlocked) return true;
  const pin = await askPin({ title: "Code PIN", label });
  if (!pin) return false;
  const ok = await api.unlock(pin);
  if (!ok) toast("Code incorrect");
  return !!ok;
}

/** Boîte de confirmation modale → Promise<boolean> (remplace window.confirm, muet dans WKWebView sur macOS). */
export function askConfirm({ title = "Confirmation", label = "", ok = "Confirmer", cancel = "Annuler", danger = false } = {}) {
  return new Promise((resolve) => {
    let done = false;
    const finish = (v) => {
      if (done) return;
      done = true;
      resolve(v);
      layer.close();
    };
    const okBtn = h("button", { class: "btn" + (danger ? " danger" : ""), onClick: () => finish(true) }, ok);
    const cancelBtn = h("button", { class: "btn ghost", onClick: () => finish(false) }, cancel);
    const body = h("div", { class: "ask" },
      label ? h("p", { class: "muted" }, label) : null,
      h("div", { class: "row wrap" }, okBtn, cancelBtn));
    const layer = sheet({ title, content: body, onClose: () => { if (!done) { done = true; resolve(false); } } });
    setTimeout(() => (document.body.classList.contains("kbd") ? cancelBtn : okBtn).focus({ preventScroll: true }), 100);
  });
}

/** Menu d'actions simple : liste de [libellé, fonction, {danger}]. */
export function actionSheet(title, actions) {
  const body = h("div", { class: "catlist" },
    actions.filter(Boolean).map(([label, fn, opts = {}]) =>
      h("button", { class: "cat-row" + (opts.on ? " on" : "") + (opts.danger ? " danger" : ""), onClick: () => { layer.close(); setTimeout(fn, 60); } },
        h("span", null, label), opts.hint ? h("span", { class: "muted" }, opts.hint) : null)));
  const layer = sheet({ title, content: body });
  return layer;
}
