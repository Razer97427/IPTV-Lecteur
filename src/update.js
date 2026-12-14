import { openUrl } from "@tauri-apps/plugin-opener";
import { api } from "./api.js";
import { h, icon, toast, errMsg } from "./util.js";
import { sheet } from "./nav.js";

const KEY = "iptv.update"; // { last: dernière recherche (s), skip: version que l'utilisateur a mise de côté }
const read = () => { try { return JSON.parse(localStorage.getItem(KEY)) || {}; } catch { return {}; } };
const write = (patch) => { try { localStorage.setItem(KEY, JSON.stringify({ ...read(), ...patch })); } catch { /* stockage indisponible */ } };

const isAndroid = () => /android/i.test(navigator.userAgent);
const mo = (n) => (n ? ` (${(n / 1048576).toFixed(1).replace(".", ",")} Mo)` : "");

/** Interroge GitHub ; jette une erreur lisible si la recherche échoue. */
export const lookup = () => api.checkUpdate();

/** Lance le téléchargement du fichier adapté à l'appareil (le navigateur du système s'en charge). */
export async function download(info) {
  const url = info.asset_url || info.page_url;
  if (!url) return toast("Aucun fichier de mise à jour trouvé pour cet appareil", 3500);
  try {
    await openUrl(url);
    toast(isAndroid()
      ? "Téléchargement lancé : une fois terminé, ouvre le fichier pour installer (autorise l'installation si Android le demande)"
      : "Téléchargement lancé : ferme l'app puis lance le nouveau fichier", 6000);
  } catch (e) {
    toast(errMsg(e), 4000);
  }
}

/** Notes de la version, en texte simple. */
export function notesEl(info) {
  const lines = (info.notes || "").replace(/\*\*/g, "").split("\n").map((l) => l.trim()).filter(Boolean);
  return h("div", { class: "upd-notes" }, lines.length ? lines.map((l) => h("p", null, l.replace(/^[-*]\s+/, "• "))) : h("p", { class: "muted" }, "Pas de notes pour cette version."));
}

/** Petite carte en bas de l'écran : « Nouvelle version disponible ». */
export function showBanner(info) {
  document.querySelector(".upd-banner")?.remove();
  const close = () => el.remove();
  const el = h("div", { class: "upd-banner" },
    icon("download", 22),
    h("div", { class: "ub-text" },
      h("div", { class: "ub-title" }, `Nouvelle version ${info.latest}`),
      h("div", { class: "ub-sub" }, `Tu as la ${info.current}${info.asset_url ? mo(info.asset_size) : ""}`)),
    h("div", { class: "ub-btns" },
      h("button", { class: "btn", onClick: () => { close(); download(info); } }, "Télécharger"),
      h("button", { class: "btn ghost", onClick: () => sheet({ title: `Version ${info.latest}`, content: notesEl(info) }) }, "Nouveautés"),
      h("button", { class: "btn ghost", onClick: () => { write({ skip: info.latest }); close(); } }, "Plus tard")));
  document.body.append(el);
}

/** Au lancement : au plus une recherche par jour, silencieuse si rien de nouveau ou pas de réseau. */
export async function autoCheck() {
  try {
    const cfg = await api.getSettings();
    if (cfg.check_updates === false) return;
    const now = Date.now() / 1000;
    const st = read();
    if (st.last && now - st.last < 24 * 3600) return;
    write({ last: now });
    const info = await lookup();
    if (info.available && st.skip !== info.latest) showBanner(info);
  } catch { /* hors ligne : on réessaiera au prochain lancement */ }
}
