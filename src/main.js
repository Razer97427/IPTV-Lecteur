import { autoCheck } from "./update.js";
import "./styles.css";
import { api, inTauri, on } from "./api.js";
import { h, icon, toast, errMsg, expiryInfo } from "./util.js";
import { initFocus, focusEl } from "./focus.js";
import { renderLogin } from "./screens/login.js";
import { createBrowse } from "./screens/browse.js";
import { createHome } from "./screens/home.js";
import { createDownloads } from "./screens/downloads.js";
import logoUrl from "./logo.png";
import { createSettings } from "./screens/settings.js";
import { openGuide, resetGuide } from "./screens/guide.js";
import { resetBrowse } from "./screens/browse.js";
import { openSearch } from "./screens/search.js";
import { openPlayer } from "./player.js";

const root = document.getElementById("app");

// ---------------------------------------------------------------- mise en page (téléphone / grand écran / TV)
const TV_UA = /Android TV|AndroidTV|AFTT|AFTM|AFTS|AFTB|AFTN|BRAVIA|SmartTV|GoogleTV|Chromecast|MiBOX|SHIELD|Tizen|Web0S/i;

function applyLayout() {
  const mode = localStorage.getItem("ui_mode") || "auto"; // auto | phone | tv
  const tv = mode === "tv" || (mode === "auto" && TV_UA.test(navigator.userAgent));
  const wide = mode !== "phone" && (tv || window.innerWidth >= 900);
  document.documentElement.dataset.layout = wide ? "wide" : "phone";
  document.documentElement.classList.toggle("tv", tv);
  // à la télécommande, le focus doit toujours être visible
  document.body.classList.toggle("kbd", tv || document.body.classList.contains("kbd"));
}
window.addEventListener("resize", applyLayout);
applyLayout();
initFocus();

// numéro de version : toujours visible, en tout petit, en bas à droite (sous le lecteur et les fiches)
import("@tauri-apps/api/app")
  .then((m) => m.getVersion())
  .then((v) => document.body.append(h("div", { id: "ver" }, "v" + v)))
  .catch(() => {});

const app = {
  profile: null,
  counts: null,
  account: null,
  fetchedAt: 0,
  openGuide: () => openGuide(app),
  openSearch: () => openSearch(app),
  views: {},
  goTab: (id) => shell?.go(id),
  reload: (refresh) => connectProfile(app.profile, refresh),
  /** Ouvre (connecte) un profil : { id, name } suffit. */
  connect: (p) => connectProfile(p),
  logout: () => {
    destroyShell();
    showLogin();
  },
  applyLayout,
  settingsChanged: () => Object.values(app.views).forEach((v) => v.kind && v.refresh()),
};

let shell = null;
let updateTimer = 0;

function overlay(text) {
  const t = h("div", { class: "ov-text" }, text);
  const sub = h("div", { class: "ov-sub" }, "");
  const el = h("div", { class: "overlay" }, h("div", { class: "spin big" }), t, sub);
  document.body.append(el);
  return { set: (s) => (sub.textContent = s), remove: () => el.remove() };
}

async function showLogin() {
  await renderLogin(root, { connect: (p) => connectProfile(p) });
  focusFirstIn(root);
}

function focusFirstIn(el) {
  if (!document.body.classList.contains("kbd")) return;
  setTimeout(() => {
    const f = el.querySelector(".profile, .btn, input");
    if (f) focusEl(f);
  }, 80);
}

async function connectProfile(p, refresh = false) {
  const ov = overlay(`Connexion à « ${p.name} »…`);
  const un = await on("connect-progress", (t) => ov.set(t));
  try {
    const info = await api.connect(p.id, refresh);
    app.profile = info.profile;
    app.counts = info.counts;
    app.account = info.account;
    app.fetchedAt = info.fetched_at;
    un();
    ov.remove();
    if (info.offline) toast("Serveur injoignable : catalogue en cache", 4500);
    else if (refresh) toast("Catalogue actualisé", 1800);
    // abonnement bientôt expiré (ou déjà expiré) : on prévient
    const ex = info.account ? expiryInfo(info.account.exp_date) : null;
    if (ex && ex.days !== null && ex.days <= 7) setTimeout(() => toast("Abonnement : " + ex.text, 5000), info.offline || refresh ? 2500 : 600);
    const cfg = await api.getSettings().catch(() => ({}));
    showShell(refresh ? "settings" : cfg.start_tab || "home");
  } catch (e) {
    un();
    ov.remove();
    destroyShell();
    await showLogin();
    toast(errMsg(e), 6000);
  }
}

const TABS = [
  { id: "home", label: "Accueil", icon: "home", make: () => createHome(app) },
  { id: "live", label: "Chaînes", icon: "tv", make: () => createBrowse("live", app) },
  { id: "vod", label: "Films", icon: "film", make: () => createBrowse("vod", app) },
  { id: "series", label: "Séries", icon: "series", make: () => createBrowse("series", app) },
  { id: "downloads", label: "Hors-ligne", icon: "download", make: () => createDownloads() },
  { id: "settings", label: "Réglages", icon: "settings", make: () => createSettings(app) },
];

function destroyShell() {
  Object.values(app.views).forEach((v) => v.destroy?.());
  app.views = {};
  shell = null;
  resetBrowse();
  resetGuide();
}

function showShell(startTab = "home") {
  destroyShell();
  const content = h("main", { class: "content" });
  const title = h("div", { class: "top-title" });
  const who = h("button", { class: "top-user", onClick: () => app.logout() }, icon("user", 18), h("span", null, app.profile.name));
  const searchBtn = h("button", { class: "top-search", title: "Recherche", onClick: () => app.openSearch() }, icon("search", 20));
  const bar = h("nav", { class: "tabbar" });
  const side = h("aside", { class: "sidebar" },
    h("div", { class: "side-brand" }, h("img", { class: "brand-logo", src: logoUrl, alt: "" }), "IPTV Lecteur"));

  root.replaceChildren(
    h("div", { class: "shell" }, side, h("div", { class: "main" }, h("header", { class: "topbar" }, title, searchBtn, who), content, bar))
  );

  let active = null;
  const go = (id) => {
    const tab = TABS.find((t) => t.id === id);
    if (!tab) return;
    if (!app.views[id]) {
      const v = tab.make();
      v.el.classList.add("view");
      content.append(v.el);
      app.views[id] = v;
      v.mount && v.mount();
    } else if (["home", "downloads"].includes(id)) {
      app.views[id].refresh && app.views[id].refresh();
    }
    Object.entries(app.views).forEach(([k, v]) => v.el.classList.toggle("active", k === id));
    document.querySelectorAll("[data-tab]").forEach((b) => b.classList.toggle("on", b.dataset.tab === id));
    title.textContent = tab.label;
    active = id;
  };

  TABS.forEach((t) => {
    bar.append(h("button", { "data-tab": t.id, onClick: () => go(t.id) }, icon(t.icon, 22), h("span", null, t.label)));
    side.append(h("button", { class: "nav-item", "data-tab": t.id, onClick: () => go(t.id) }, icon(t.icon, 24), h("span", null, t.label)));
  });
  // grands écrans / TV : accès direct à la recherche et au guide dans le menu latéral
  side.insertBefore(h("button", { class: "nav-item", onClick: () => app.openSearch() }, icon("search", 24), h("span", null, "Recherche")), side.children[1]);
  const guideItem = h("button", { class: "nav-item", onClick: () => app.openGuide() }, icon("guide", 24), h("span", null, "Guide TV"));
  side.insertBefore(guideItem, side.querySelector('[data-tab="vod"]'));
  side.append(h("div", { class: "nav-spacer" }), h("button", { class: "nav-item", onClick: () => app.logout() }, icon("user", 24), h("span", null, app.profile.name)));

  shell = { go };
  if (!updateTimer) updateTimer = setTimeout(autoCheck, 6000); // recherche de mise à jour, discrète
  go(TABS.some((t) => t.id === startTab) ? startTab : "home");
  if (document.body.classList.contains("kbd")) setTimeout(() => { const n = side.querySelector(".nav-item.on"); n && n.offsetParent && focusEl(n); }, 120);
}

// ---------------------------------------------------------------- mise à jour du catalogue en arrière-plan
let bgBusy = false;
let bgLastTry = 0;
async function maybeRefresh() {
  if (bgBusy || !app.profile || !shell) return;
  const nowS = Date.now() / 1000;
  if (nowS - bgLastTry < 1800) return; // au plus un essai toutes les 30 min
  if (document.querySelector(".player, .detail, .guide, .gsearch, .sheet-back, .overlay")) return; // on ne dérange pas l'utilisateur
  try {
    const cfg = await api.getSettings();
    if (!cfg.refresh_hours || nowS - app.fetchedAt < cfg.refresh_hours * 3600) return;
    bgBusy = true;
    bgLastTry = nowS;
    const info = await api.connect(app.profile.id, true);
    app.counts = info.counts;
    app.account = info.account;
    app.fetchedAt = info.fetched_at;
    if (!info.offline) {
      toast("Catalogue mis à jour", 2200);
      Object.values(app.views).forEach((v) => v.refresh && v.refresh());
    }
  } catch { /* hors-ligne : on réessaiera plus tard */ }
  bgBusy = false;
}
setInterval(maybeRefresh, 5 * 60 * 1000);

// ---------------------------------------------------------------- rappels de programmes
function showReminder(r) {
  document.querySelector(".reminder")?.remove();
  const close = () => { clearTimeout(timer); el.remove(); };
  const el = h("div", { class: "reminder" },
    icon("bell", 22),
    h("div", { class: "rm-main" }, h("div", { class: "rm-title" }, r.title), h("div", { class: "rm-sub" }, `Commence bientôt sur ${r.chan_name}`)),
    h("button", { class: "btn", onClick: () => { close(); openPlayer({ kind: "live", id: r.chan_id, title: r.chan_name, logo: r.logo }); } }, "Regarder"),
    h("button", { class: "icon-btn", onClick: close }, icon("close", 18)));
  document.body.append(el);
  const timer = setTimeout(close, 90000);
  if (document.body.classList.contains("kbd")) setTimeout(() => el.querySelector(".btn")?.focus(), 60);
}
on("reminder", showReminder).catch(() => {});

async function boot() {
  if (!inTauri()) {
    root.append(h("div", { class: "empty" }, h("p", null, "Cette interface doit être lancée via Tauri (npm run tauri dev).")));
    return;
  }
  try {
    const [settings, profiles] = await Promise.all([api.getSettings(), api.listProfiles()]);
    const last = profiles.find((p) => p.id === settings.last_profile);
    if (settings.auto_connect && last) connectProfile(last);
    else showLogin();
  } catch (e) {
    root.append(h("div", { class: "empty" }, h("p", null, errMsg(e))));
  }
}

boot();
