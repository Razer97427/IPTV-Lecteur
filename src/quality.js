import { api } from "./api.js";
import { h, toast, errMsg, fmtBytes } from "./util.js";

/**
 * Bloc « Qualité du fichier » d'un film ou d'un épisode, avant la lecture.
 * - tout de suite : ce que le serveur Xtream annonce (résolution, débit, codecs, audio) ;
 * - à la demande : les réglages d'encodage x264 / x265, lus dans le début du fichier.
 * Chaque ligne reçoit une note : bon / moyen / mauvais.
 */

const VCODEC = { h264: "AVC (H.264)", hevc: "HEVC (H.265)", av1: "AV1", vp9: "VP9", mpeg4: "MPEG-4 Part 2 (XviD / DivX)", mpeg2video: "MPEG-2" };
const ACODEC = { ac3: "AC-3 (Dolby Digital)", eac3: "E-AC-3 (Dolby Digital Plus)", truehd: "Dolby TrueHD", dts: "DTS", aac: "AAC", mp3: "MP3", opus: "Opus", flac: "FLAC", vorbis: "Vorbis" };
const LANG = {
  fre: "Français", fra: "Français", fr: "Français", eng: "Anglais", en: "Anglais", spa: "Espagnol", es: "Espagnol", ger: "Allemand", deu: "Allemand",
  de: "Allemand", ita: "Italien", it: "Italien", por: "Portugais", pt: "Portugais", ara: "Arabe", ar: "Arabe", jpn: "Japonais", ja: "Japonais",
  kor: "Coréen", tur: "Turc", dut: "Néerlandais", nld: "Néerlandais", rus: "Russe", chi: "Chinois", zho: "Chinois", hin: "Hindi",
};
const NOTE = { good: "Bon", mid: "Moyen", bad: "Mauvais", none: "" };

const channels = (n, layout) => (n >= 8 ? "7.1" : n >= 6 ? "5.1" : n === 2 ? "2.0 (stéréo)" : n === 1 ? "1.0 (mono)" : n ? n + " canaux" : layout || "");
const kbps = (n) => (n >= 1000 ? (n / 1000).toFixed(1).replace(".0", "") + " Mb/s" : n + " kb/s");

/** Lignes [libellé, valeur, note] à partir des infos du serveur. */
export function techRows(t) {
  const rows = [];
  const hevc = t.vcodec === "hevc" || t.vcodec === "av1";
  if (t.width && t.height) {
    const w = t.width, ht = t.height;
    const name = w >= 3800 ? "4K" : w >= 1900 || ht >= 1060 ? "Full HD" : w >= 1270 || ht >= 710 ? "HD" : "SD";
    // 1920×800 (format cinéma) reste du Full HD : on regarde surtout la largeur
    const std = [3840, 1920, 1280].includes(w) || [2160, 1080, 720].includes(ht);
    const note = !std ? "bad" : name === "HD" ? "mid" : name === "SD" ? "bad" : "good";
    rows.push(["Résolution", `${w} × ${ht} (${name}${std ? "" : ", taille inhabituelle"})`, note]);
  }
  const vb = t.vbitrate || (t.bitrate ? Math.max(0, t.bitrate - (t.abitrate || 0)) : 0);
  if (vb) {
    const big = t.height >= 1000 || t.width >= 1900;
    const good = (big ? 3000 : 1500) * (hevc ? 0.6 : 1);
    const bad = 1000 * (hevc ? 0.6 : 1);
    rows.push(["Débit vidéo", kbps(vb) + (t.vbitrate ? "" : " (estimé)"), vb < bad ? "bad" : vb >= good ? "good" : "mid"]);
  }
  if (t.vcodec) {
    const extra = [t.vprofile, t.bit_depth >= 10 ? t.bit_depth + " bits" : "", t.hdr, t.fps ? t.fps + " i/s" : ""].filter(Boolean).join(" · ");
    const note = ["h264", "hevc", "av1"].includes(t.vcodec) ? "good" : ["mpeg4", "mpeg2video"].includes(t.vcodec) ? "mid" : "none";
    rows.push(["Codec vidéo", (VCODEC[t.vcodec] || t.vcodec.toUpperCase()) + (extra ? " · " + extra : ""), note]);
  }
  if (t.acodec) {
    const name = (ACODEC[t.acodec] || t.acodec.toUpperCase()) + (t.aprofile && t.acodec === "dts" ? " " + t.aprofile : "");
    const ch = channels(t.channels, t.layout);
    const rich = ["ac3", "eac3", "truehd", "dts", "flac"].includes(t.acodec);
    const note = t.channels >= 6 && rich ? "good" : t.channels >= 6 ? "mid" : t.channels && t.channels <= 2 && !t.lang ? "bad" : "mid";
    rows.push(["Audio", [name, ch, t.abitrate ? kbps(t.abitrate) : ""].filter(Boolean).join(" · "), note]);
  }
  if (t.acodec || t.lang) rows.push(["Langue audio", t.lang ? LANG[t.lang] || t.lang.toUpperCase() : "Non indiquée", t.lang ? "good" : "bad"]);
  return rows;
}

/** Ligne « Encodage » à partir de la signature x264 / x265. */
export function encoderRows(e) {
  if (!e.found) return [["Encodage", `Aucune signature x264 / x265 dans les ${fmtBytes(e.bytes_read)} lus (encodage matériel ou autre outil)`, "none"]];
  const o = Object.fromEntries(e.options);
  const n = (k) => (o[k] != null ? Number(o[k]) : null);
  const subme = n("subme"), ref = n("ref"), la = n("rc_lookahead");
  const rc = o.crf ? "crf=" + o.crf : o.bitrate ? "bitrate=" + o.bitrate : o.rc || "";
  const shown = ["subme", "ref", "rc_lookahead", "me", "bframes"].filter((k) => o[k] != null).map((k) => `${k}=${o[k]}`);
  let preset = "", note = "none";
  if (e.encoder === "x264" && subme != null) {
    // preset x264 déduit de subme (valeur propre à chaque preset)
    const P = { 0: "ultrafast", 1: "superfast", 2: "veryfast", 4: "faster", 6: "fast", 7: "medium", 8: "slow", 9: "slower", 10: "veryslow", 11: "placebo" };
    preset = P[subme] ? "preset ≈ " + P[subme] : "";
    note = subme <= 6 ? "bad" : subme >= 7 && (ref ?? 0) >= 3 && (la ?? 0) >= 40 ? "good" : "mid";
  } else if (e.encoder === "x265" && subme != null) {
    preset = subme >= 3 ? "preset ≈ slow ou plus" : "preset ≈ medium ou plus rapide";
    note = subme >= 3 ? "good" : "mid";
  }
  return [["Encodage", [e.encoder + (e.version ? " " + e.version : ""), preset, shown.join(" "), rc].filter(Boolean).join(" · "), note]];
}

const row = ([label, value, note]) =>
  h("div", { class: "q-row" }, h("span", { class: "q-label" }, label), h("span", { class: "q-val" }, value), note !== "none" ? h("span", { class: "q-note " + note }, NOTE[note]) : h("span"));

/**
 * Section complète. `target` = { kind: "vod" | "episode", id, ext }.
 * `tech` peut être null (serveur muet ou playlist M3U) : il reste l'analyse du fichier.
 */
export function qualitySection(tech, target) {
  const list = h("div", { class: "q-list" });
  const rows = tech ? techRows(tech) : [];
  list.append(...(rows.length ? rows.map(row) : [h("p", { class: "muted small" }, "Le serveur ne donne pas d'infos techniques pour ce titre.")]));
  const enc = h("div", { class: "q-list" });
  const btn = h("button", { class: "btn ghost sm", onClick: async () => {
    btn.disabled = true;
    btn.textContent = "Analyse en cours…";
    try {
      const e = await api.probeEncoder(target);
      enc.replaceChildren(...encoderRows(e).map(row));
      btn.remove();
    } catch (err) {
      toast(errMsg(err), 4000);
      btn.disabled = false;
      btn.textContent = "Réessayer l'analyse";
    }
  } }, "Analyser l'encodage");
  return h("div", { class: "quality" },
    h("h3", null, "Qualité du fichier"),
    list, enc,
    h("div", { class: "q-foot" }, btn,
      h("span", { class: "muted small" }, "Lit le début du fichier (quelques Mo). Peut échouer si un téléchargement utilise déjà ta connexion au serveur.")));
}
