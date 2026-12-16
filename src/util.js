export const $ = (sel, el = document) => el.querySelector(sel);

/** Mini hyperscript : h('div', {class:'x', onClick}, enfants...) */
export function h(tag, props, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v == null || v === false) continue;
    if (k === "class") el.className = v;
    else if (k === "style" && typeof v === "object") Object.assign(el.style, v);
    else if (k === "html") el.innerHTML = v;
    else if (k.startsWith("on") && typeof v === "function") el.addEventListener(k.slice(2).toLowerCase(), v);
    else if (v === true) el.setAttribute(k, "");
    else el.setAttribute(k, v);
  }
  for (const c of children.flat(Infinity)) {
    if (c == null || c === false) continue;
    el.append(c.nodeType ? c : document.createTextNode(String(c)));
  }
  return el;
}

export const icons = {
  copy: '<rect x="9" y="9" width="12" height="12" rx="2"/><path d="M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v6M12 7.5v.5"/>',
  home: '<path d="M3 11.5 12 4l9 7.5V20a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z"/>',
  tv: '<rect x="3" y="5" width="18" height="12" rx="2"/><path d="M8 21h8M12 17v4"/>',
  film: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M7 4v16M17 4v16M3 9h4M3 15h4M17 9h4M17 15h4"/>',
  series: '<rect x="3" y="3" width="18" height="14" rx="2"/><path d="m10 7 5 3-5 3zM8 21h8"/>',
  download: '<path d="M12 4v11m0 0-4-4m4 4 4-4M5 20h14"/>',
  settings: '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="m21 21-4.3-4.3"/>',
  back: '<path d="m15 18-6-6 6-6"/>',
  close: '<path d="M18 6 6 18M6 6l12 12"/>',
  play: '<path d="M7 4.5v15l13-7.5z" fill="currentColor" stroke="none"/>',
  pause: '<path d="M7 5h3.5v14H7zM13.5 5H17v14h-3.5z" fill="currentColor" stroke="none"/>',
  heart: '<path d="M12 20.5s-7.5-4.6-9.3-9.3C1.5 7.9 3.4 4.5 6.8 4.5c2 0 3.5 1.1 5.2 3 1.7-1.9 3.2-3 5.2-3 3.4 0 5.3 3.4 4.1 6.7-1.8 4.7-9.3 9.3-9.3 9.3z"/>',
  next: '<path d="M6 5v14l9-7zM17 5v14" />',
  prev: '<path d="M18 5v14l-9-7zM7 5v14" />',
  fwd: '<path d="M12 5V2l5 4-5 4V7a7 7 0 1 0 7 7"/><text x="8.2" y="16.5" font-size="6.5" fill="currentColor" stroke="none" font-weight="700">10</text>',
  rew: '<path d="M12 5V2L7 6l5 4V7a7 7 0 1 1-7 7"/><text x="8.2" y="16.5" font-size="6.5" fill="currentColor" stroke="none" font-weight="700">10</text>',
  more: '<circle cx="12" cy="5" r="1.6" fill="currentColor"/><circle cx="12" cy="12" r="1.6" fill="currentColor"/><circle cx="12" cy="19" r="1.6" fill="currentColor"/>',
  full: '<path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"/>',
  rec: '<circle cx="12" cy="12" r="6" fill="currentColor"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/>',
  refresh: '<path d="M20 11a8 8 0 1 0-2.3 5.7M20 4v7h-7"/>',
  sort: '<path d="M7 4v16m0 0-3-3m3 3 3-3M17 20V4m0 0-3 3m3-3 3 3"/>',
  user: '<circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/>',
  chevron: '<path d="m6 9 6 6 6-6"/>',
  check: '<path d="m5 12 5 5 9-10"/>',
  moon: '<path d="M20 14.5A8 8 0 0 1 9.5 4 8 8 0 1 0 20 14.5z"/>',
  lock: '<rect x="5" y="11" width="14" height="9" rx="2"/><path d="M8 11V8a4 4 0 0 1 8 0v3"/>',
  pin: '<path d="M12 17v5M8 3h8l-1 6 3 4H6l3-4z"/>',
  eyeoff: '<path d="M3 3l18 18M10.6 6.1A9.8 9.8 0 0 1 12 6c5 0 8.5 4 9.5 6a14 14 0 0 1-2.6 3.4M6.5 7.6A14 14 0 0 0 2.5 12C3.5 14 7 18 12 18c1.3 0 2.5-.3 3.5-.7M9.9 10a3 3 0 0 0 4.1 4.1"/>',
  folder: '<path d="M3 6a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
  guide: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 9h18M9 9v11"/>',
  bell: '<path d="M18 16v-5a6 6 0 1 0-12 0v5l-2 2h16zM10 21h4"/>',
  subs: '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="M7 11h4M13 11h4M7 15h2M11 15h6"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  list: '<path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/>',
  replay: '<path d="M3 12a9 9 0 1 0 3-6.7M3 4v5h5M12 8v4l3 2"/>',
  backspace: '<path d="M21 5H9l-6 7 6 7h12z"/><path d="m13 9 4 6M17 9l-4 6"/>',
};

/** « Aujourd'hui », « Demain », « Hier » ou « lundi 5 déc. ». */
export const fmtDay = (ts) => {
  const d = new Date(ts * 1000);
  const t0 = new Date(); t0.setHours(0, 0, 0, 0);
  const diff = Math.round((new Date(d).setHours(0, 0, 0, 0) - t0.getTime()) / 86400000);
  if (diff === 0) return "Aujourd'hui";
  if (diff === 1) return "Demain";
  if (diff === -1) return "Hier";
  return d.toLocaleDateString("fr-FR", { weekday: "long", day: "numeric", month: "short" });
};

export function icon(name, size = 22, extra = "") {
  const s = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  s.setAttribute("viewBox", "0 0 24 24");
  s.setAttribute("width", size);
  s.setAttribute("height", size);
  s.setAttribute("fill", "none");
  s.setAttribute("stroke", "currentColor");
  s.setAttribute("stroke-width", "2");
  s.setAttribute("stroke-linecap", "round");
  s.setAttribute("stroke-linejoin", "round");
  s.setAttribute("class", "ico " + extra);
  s.innerHTML = icons[name] || "";
  return s;
}

export function fmtTime(sec) {
  if (!isFinite(sec) || sec < 0) return "0:00";
  sec = Math.floor(sec);
  const hh = Math.floor(sec / 3600);
  const mm = Math.floor((sec % 3600) / 60);
  const ss = sec % 60;
  return hh > 0 ? `${hh}:${String(mm).padStart(2, "0")}:${String(ss).padStart(2, "0")}` : `${mm}:${String(ss).padStart(2, "0")}`;
}

export function fmtBytes(n) {
  if (!n) return "0 Mo";
  const u = ["o", "Ko", "Mo", "Go", "To"];
  let i = 0;
  while (n >= 1024 && i < u.length - 1) {
    n /= 1024;
    i++;
  }
  return `${n.toFixed(n >= 100 || i < 2 ? 0 : 1)} ${u[i]}`;
}

export function fmtClock(ts) {
  const d = new Date(ts * 1000);
  return d.toLocaleTimeString("fr-FR", { hour: "2-digit", minute: "2-digit" });
}

export function fmtDate(ts) {
  if (!ts) return "—";
  const n = Number(ts);
  if (!n) return String(ts);
  return new Date(n * 1000).toLocaleDateString("fr-FR", { day: "2-digit", month: "long", year: "numeric" });
}

/** Expiration d'un abonnement : `exp` = timestamp Unix en secondes (vide ou 0 = illimité). days = jours restants (négatif si expiré). */
export function expiryInfo(exp) {
  const n = Number(exp);
  if (!exp || !n) return { text: "Illimité", cls: "", days: null };
  const days = Math.ceil((n * 1000 - Date.now()) / 86400000);
  const date = fmtDate(n);
  if (days < 0) return { text: `Expiré le ${date}`, cls: "bad", days };
  if (days === 0) return { text: `${date} · expire aujourd'hui`, cls: "bad", days };
  return { text: `${date} · dans ${days} jour${days > 1 ? "s" : ""}`, cls: days <= 7 ? "warn" : "ok", days };
}

export function errMsg(e) {
  return typeof e === "string" ? e : e?.message || JSON.stringify(e);
}

/** Image avec repli sur une pastille (initiale du nom). */
export function logo(url, name, cls = "") {
  const wrap = h("div", { class: "logo " + cls });
  const initial = (name || "?").trim().charAt(0).toUpperCase();
  const fallback = () => {
    wrap.textContent = initial;
    wrap.classList.add("noimg");
    let hash = 0;
    for (const ch of name || "?") hash = (hash * 31 + ch.charCodeAt(0)) % 360;
    wrap.style.setProperty("--h", hash);
  };
  if (!url || !/^https?:/i.test(url)) {
    fallback();
    return wrap;
  }
  const img = h("img", { src: url, loading: "lazy", decoding: "async", referrerpolicy: "no-referrer", alt: "" });
  img.addEventListener("error", () => {
    img.remove();
    fallback();
  });
  wrap.append(img);
  return wrap;
}

let toastTimer;
export function toast(msg, ms = 2600) {
  let t = $("#toast");
  if (!t) {
    t = h("div", { id: "toast" });
  }
  const host = document.fullscreenElement || document.body;
  if (t.parentNode !== host) host.append(t);
  t.textContent = msg;
  t.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove("show"), ms);
}

export const debounce = (fn, ms) => {
  let t;
  return (...a) => {
    clearTimeout(t);
    t = setTimeout(() => fn(...a), ms);
  };
};

/** Copie un texte dans le presse-papiers (avec repli pour les WebView qui refusent l'API moderne). */
export async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.setAttribute("readonly", "");
    ta.style.cssText = "position:fixed;top:-1000px;opacity:0";
    document.body.append(ta);
    ta.select();
    let ok = false;
    try { ok = document.execCommand("copy"); } catch { ok = false; }
    ta.remove();
    return ok;
  }
}

/** Copie le lien direct d'un film ou d'un épisode. */
export async function copyStreamLink(api, target) {
  try {
    const s = await api.resolveStream(target);
    toast((await copyText(s.direct)) ? "Lien copié" : "Copie impossible sur cet appareil", 3000);
  } catch (e) {
    toast(errMsg(e), 4000);
  }
}
