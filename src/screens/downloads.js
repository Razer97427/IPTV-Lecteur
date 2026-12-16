import { api, on } from "../api.js";
import { h, icon, logo, fmtBytes, fmtClock, toast, errMsg } from "../util.js";
import { openPlayer } from "../player.js";
import { askConfirm } from "../dialogs.js";

const STATE_LABEL = {
  queued: "En attente…",
  downloading: "Téléchargement",
  paused: "En pause",
  done: "Terminé",
  error: "Erreur",
  recording: "Enregistrement en cours",
};

export function createDownloads() {
  const el = h("div", { class: "downloads" });
  const listEl = h("div", { class: "dl-list" });
  const summary = h("div", { class: "dl-summary muted" });
  const planBox = h("div", { class: "plan" });
  el.append(planBox, summary, listEl);
  let planned = { reminders: [], schedules: [] };
  const recs = new Map();
  const speeds = new Map(); // id -> {t, done, bps}
  const unlisten = [];

  const ext = (r) => (r.file.split(".").pop() || "").toLowerCase();

  function rowFor(r) {
    const pct = r.total ? Math.min(100, (r.done / r.total) * 100) : 0;
    const sp = speeds.get(r.id);
    const active = r.state === "downloading" || r.state === "recording";
    let sub = STATE_LABEL[r.state] || r.state;
    if (r.state === "downloading") sub += ` · ${fmtBytes(r.done)}${r.total ? " / " + fmtBytes(r.total) : ""}` + (sp?.bps ? ` · ${fmtBytes(sp.bps)}/s` : "");
    else if (r.state === "recording") sub += ` · ${fmtBytes(r.done)}`;
    else if (r.state === "done") sub += ` · ${fmtBytes(r.total || r.done)}`;
    else if (r.state === "paused") sub += ` · ${fmtBytes(r.done)}${r.total ? " / " + fmtBytes(r.total) : ""}`;
    else if (r.state === "error") sub += ` : ${r.error}`;

    const btns = [];
    if (r.state === "done")
      btns.push(h("button", { class: "icon-btn", onClick: () => openPlayer({ kind: "local", id: r.id, localId: r.id, localExt: ext(r), title: r.title, logo: r.logo }) }, icon("play", 22)));
    else if (active) btns.push(h("button", { class: "icon-btn", onClick: () => api.pauseDownload(r.id) }, icon(r.record ? "close" : "pause", 22)));
    else if (r.state === "paused" || r.state === "error") btns.push(h("button", { class: "icon-btn", onClick: () => api.resumeDownload(r.id) }, icon("refresh", 20)));
    btns.push(h("button", { class: "icon-btn", onClick: async () => {
      if (!(await askConfirm({ title: "Supprimer", label: `Supprimer « ${r.title} » ?`, ok: "Supprimer", danger: true }))) return;
      await api.removeDownload(r.id);
    } }, icon("trash", 20)));

    return h("div", { class: "dl", "data-id": r.id },
      logo(r.logo, r.title, "wide dl-thumb"),
      h("div", { class: "dl-main" },
        h("div", { class: "dl-title" }, (r.record ? "● " : "") + r.title),
        h("div", { class: "dl-sub" + (r.state === "error" ? " err" : "") }, sub),
        r.state !== "done" ? h("div", { class: "bar" + (r.record ? " indet" : "") }, h("i", { style: { width: (r.record ? 100 : pct) + "%" } })) : null),
      btns);
  }

  const SCHED = { pending: "Programmé", recording: "Enregistrement en cours", done: "Terminé", missed: "Manqué (appli fermée)", error: "Erreur" };
  const when = (ts) => new Date(ts * 1000).toLocaleDateString("fr-FR", { weekday: "short", day: "numeric", month: "short" }) + " " + fmtClock(ts);

  async function loadPlanned() {
    try { planned = await api.listPlanned(); } catch { planned = { reminders: [], schedules: [] }; }
    drawPlanned();
  }

  function drawPlanned() {
    const sch = [...planned.schedules].sort((a, b) => a.start - b.start);
    const rem = [...planned.reminders].sort((a, b) => a.start - b.start);
    if (!sch.length && !rem.length) return planBox.replaceChildren();
    planBox.replaceChildren(
      h("h3", { class: "plan-h" }, "Programmé"),
      ...sch.map((s) => h("div", { class: "dl plan-row" }, logo(s.logo, s.chan_name, "wide dl-thumb"),
        h("div", { class: "dl-main" }, h("div", { class: "dl-title" }, "⏺ " + s.title), h("div", { class: "dl-sub" }, `${s.chan_name} · ${when(s.start)} – ${fmtClock(s.end)} · ${SCHED[s.state] || s.state}`)),
        h("button", { class: "icon-btn", title: s.state === "recording" ? "Arrêter" : "Annuler", onClick: async () => { await api.cancelSchedule(s.id); loadPlanned(); } }, icon(s.state === "recording" ? "close" : "trash", 20)))),
      ...rem.map((r) => h("div", { class: "dl plan-row" }, logo(r.logo, r.chan_name, "wide dl-thumb"),
        h("div", { class: "dl-main" }, h("div", { class: "dl-title" }, "⏰ " + r.title), h("div", { class: "dl-sub" }, `${r.chan_name} · rappel ${when(r.start)}`)),
        h("button", { class: "icon-btn", title: "Supprimer le rappel", onClick: async () => { await api.removeReminder(r.id); loadPlanned(); } }, icon("trash", 20)))));
  }

  function draw() {
    const all = [...recs.values()].sort((a, b) => b.created - a.created);
    const used = all.filter((r) => r.state === "done").reduce((s, r) => s + (r.total || r.done), 0);
    summary.textContent = all.length ? `${all.length} élément${all.length > 1 ? "s" : ""} · ${fmtBytes(used)} utilisés` : "";
    if (!all.length) {
      listEl.replaceChildren(h("div", { class: "empty" }, h("p", null, "Aucun téléchargement."), h("p", { class: "muted" }, "Ouvre un film ou un épisode et touche ⬇ pour le garder hors-ligne. Dans le lecteur d'une chaîne, ⏺ enregistre le direct.")));
      return;
    }
    listEl.replaceChildren(...all.map(rowFor));
  }

  function update(r) {
    const prev = speeds.get(r.id);
    const now = performance.now();
    if (prev && r.done >= prev.done && now - prev.t > 300) {
      speeds.set(r.id, { t: now, done: r.done, bps: ((r.done - prev.done) / (now - prev.t)) * 1000 });
    } else if (!prev) speeds.set(r.id, { t: now, done: r.done, bps: 0 });
    const known = recs.has(r.id);
    const stateChanged = known && recs.get(r.id).state !== r.state;
    recs.set(r.id, r);
    if (!known || stateChanged) return draw();
    const node = listEl.querySelector(`[data-id="${r.id}"]`);
    if (node) node.replaceWith(rowFor(r));
  }

  return {
    el,
    async mount() {
      try { (await api.listDownloads()).forEach((r) => recs.set(r.id, r)); } catch (e) { toast(errMsg(e)); }
      draw();
      loadPlanned();
      unlisten.push(await on("planned-changed", loadPlanned));
      unlisten.push(await on("download", update));
      unlisten.push(await on("download-removed", (id) => { recs.delete(id); speeds.delete(id); draw(); }));
    },
    refresh() { draw(); loadPlanned(); },
    destroy() { unlisten.forEach((u) => u()); unlisten.length = 0; },
  };
}
