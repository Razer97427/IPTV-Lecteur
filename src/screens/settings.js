import { api, on } from "../api.js";
import { h, expiryInfo, toast, errMsg } from "../util.js";
import { openProvision } from "./provision.js";
import { sheet } from "../nav.js";
import { askConfirm, askPin, askText, ensureUnlocked } from "../dialogs.js";
import { getVersion } from "@tauri-apps/api/app";
import { nativeAvailable } from "../nativeplayer.js";
import { lookup as lookupUpdate, download as downloadUpdate, notesEl } from "../update.js";

const HOURS = [["Manuelle uniquement", 0], ["Toutes les heures", 1], ["Toutes les 6 heures", 6], ["Toutes les 12 heures", 12], ["Une fois par jour", 24], ["Tous les 3 jours", 72], ["Une fois par semaine", 168]];
const TABS = [["Accueil", "home"], ["Chaînes", "live"], ["Films", "vod"], ["Séries", "series"], ["Hors-ligne", "downloads"]];
const fmtWhen = (ts) => (ts ? new Date(ts * 1000).toLocaleString("fr-FR", { dateStyle: "medium", timeStyle: "short" }) : "—");

export function createSettings(app) {
  const el = h("div", { class: "settings" });

  async function mount() {
    const s = await api.getSettings();
    const account = await api.getAccount().catch(() => null);
    const pin = await api.pinStatus().catch(() => ({ set: false, unlocked: false }));
    const epg = await api.epgStatus().catch(() => ({ loaded: false }));
    const save = async (msg = "Réglages enregistrés") => { try { await api.setSettings(s); toast(msg, 1200); app.settingsChanged && app.settingsChanged(); } catch (e) { toast(errMsg(e), 4000); throw e; } };

    // ---- briques
    const row = (label, desc, control, cls = "") =>
      h("div", { class: "set-row " + cls }, h("div", null, h("div", { class: "set-label" }, label), desc ? h("div", { class: "set-desc" }, desc) : null), control);
    const toggle = (label, desc, key, before) => {
      const sw = h("button", { class: "switch" + (s[key] ? " on" : ""), onClick: async () => {
        const next = !s[key];
        if (before && !(await before(next))) return;
        s[key] = next;
        sw.classList.toggle("on", next);
        try { await save(); } catch { s[key] = !next; sw.classList.toggle("on", !next); }
      } }, h("i"));
      return row(label, desc, sw);
    };
    const select = (label, desc, key, opts, numeric = false) => {
      const sel = h("select", { onChange: () => { s[key] = numeric ? Number(sel.value) : sel.value; save(); } },
        opts.map(([l, v]) => h("option", { value: v, selected: String(s[key]) === String(v) }, l)));
      return row(label, desc, sel, "sel");
    };
    const btnRow = (...b) => h("div", { class: "row wrap pad-t" }, ...b);
    const btn = (label, fn, cls = "ghost") => h("button", { class: "btn " + cls, onClick: fn }, label);

    const ua = h("input", { value: s.user_agent, spellcheck: "false", autocapitalize: "off", onChange: () => { s.user_agent = ua.value.trim(); save(); } });
    const uiSel = h("select", { onChange: () => { localStorage.setItem("ui_mode", uiSel.value); app.applyLayout(); toast("Interface mise à jour", 1200); } },
      [["Automatique", "auto"], ["Téléphone", "phone"], ["TV / grand écran", "tv"]].map(([l, v]) => h("option", { value: v, selected: (localStorage.getItem("ui_mode") || "auto") === v }, l)));

    // ---- TMDB
    const tm = h("input", { type: "password", value: s.tmdb_key || "", placeholder: "Clé API TMDB (v3) ou jeton v4", spellcheck: "false", autocapitalize: "off", autocomplete: "off" });
    const tmSave = async () => { s.tmdb_key = tm.value.trim(); await save(); };
    const tmShow = btn("Afficher", () => { tm.type = tm.type === "password" ? "text" : "password"; });
    const tmTest = btn("Tester & enregistrer", async () => {
      try { await api.checkTmdbKey(tm.value.trim()); await tmSave(); toast("Clé TMDB valide, enregistrée", 2200); } catch (e) { toast(errMsg(e), 3500); }
    });
    const tv = h("input", { type: "password", value: s.tvdb_key || "", placeholder: "Clé API TVDB (v4)", spellcheck: "false", autocapitalize: "off", autocomplete: "off" });
    const tvShow = btn("Afficher", () => { tv.type = tv.type === "password" ? "text" : "password"; });
    const tvTest = btn("Tester & enregistrer", async () => {
      try { await api.checkTvdbKey(tv.value.trim()); s.tvdb_key = tv.value.trim(); await save(); toast("Clé TVDB valide, enregistrée", 2200); } catch (e) { toast(errMsg(e), 3500); }
    });

    // ---- guide XMLTV
    const xml = h("input", { value: s.xmltv_url || "", placeholder: "http://mon-serveur:3001/guide-mix.xml", spellcheck: "false", autocapitalize: "off", onChange: () => { s.xmltv_url = xml.value.trim(); save(); epgInfo.textContent = "Adresse enregistrée : clique sur « Recharger le guide » pour la prendre en compte."; } });
    // résumé du guide : couverture (chaînes avec programmes / chaînes live) et état de chaque source
    const epgText = (r) => {
      if (!r.loaded) return ["Le guide n'est pas encore chargé (il se charge à l'ouverture du Guide TV)."];
      const lines = [`Guide chargé : ${r.channels}${r.total_live ? " / " + r.total_live : ""} chaînes avec programmes · ${r.programmes} programmes · ${fmtWhen(r.fetched_at)}`];
      (r.sources || []).forEach((x) => lines.push(x.ok ? `✔ ${x.label} : ${x.channels} chaînes · ${x.programmes} programmes` : `✖ ${x.label} : ${x.error}`));
      return lines;
    };
    const showEpg = (r) => epgInfo.replaceChildren(...epgText(r).map((t) => h("div", null, t)));
    const epgInfo = h("div", { class: "set-desc" });
    showEpg(epg);
    const reloadEpg = btn("Recharger le guide", async () => {
      reloadEpg.disabled = true;
      epgInfo.textContent = "Chargement du guide…";
      const un = await on("epg-progress", (t) => (epgInfo.textContent = t));
      try {
        const r = await api.loadEpg(true);
        if (r.programmes) showEpg(r);
        else epgInfo.textContent = "Guide chargé mais vide : vérifie l'adresse XMLTV (ou ton fournisseur ne propose pas de guide).";
      } catch (e) { epgInfo.textContent = errMsg(e); }
      un();
      reloadEpg.disabled = false;
    });

    // ---- stockage des téléchargements (disque, partage SMB ou NFS)
    const stBox = h("div");
    const drawStorage = () => {
      const kind = s.dl_store || "local";
      const hint = () => { if (info) info.textContent = s.dl_host && s.dl_share ? "" : "Tant que le serveur et le partage ne sont pas renseignés, les téléchargements restent sur l'appareil."; };
      let info = null;
      const field = (label, key, ph, type = "text") => {
        const i = h("input", { type, value: s[key] || "", placeholder: ph, spellcheck: "false", autocapitalize: "off", autocomplete: "off", onChange: () => { s[key] = i.value.trim(); save(); hint(); } });
        return h("div", { class: "set-row col" }, h("div", { class: "set-label" }, label), i);
      };
      const sel = h("select", { onChange: () => { s.dl_store = sel.value; save(); drawStorage(); } },
        [["Sur cet appareil", "local"], ["Partage réseau SMB (Windows, NAS, box)", "smb"], ["Partage réseau NFS (NAS, Linux)", "nfs"]].map(([l, v]) => h("option", { value: v, selected: kind === v }, l)));
      const out = [h("div", { class: "set-row sel" }, h("div", null, h("div", { class: "set-label" }, "Où enregistrer les téléchargements"), h("div", { class: "set-desc" }, "Les films, épisodes et enregistrements sont écrits directement sur le partage, sans passer par le disque de l'appareil. Les fichiers déjà téléchargés restent là où ils sont.")), sel)];
      if (kind !== "local") {
        const smb = kind === "smb";
        out.push(...[
          field("Adresse du serveur", "dl_host", smb ? "192.168.1.20 ou nas.local" : "192.168.1.20"),
          field(smb ? "Nom du partage" : "Dossier exporté (export NFS)", "dl_share", smb ? "video" : "/volume1/video"),
          field("Sous-dossier (créé si besoin)", "dl_dir", "IPTV Lecteur"),
          smb ? field("Identifiant", "dl_user", "utilisateur (ou DOMAINE\\utilisateur) ; vide = invité") : field("Utilisateur NFS (uid ou uid:gid)", "dl_user", "1000:1000"),
          smb ? field("Mot de passe", "dl_pass", "mot de passe", "password") : null,
          !smb ? h("div", { class: "set-row col" }, h("div", { class: "set-desc" }, "NFS : le serveur doit autoriser l'adresse de cet appareil en lecture/écriture. Certains serveurs exigent aussi l'option « ports non privilégiés » (Synology : autoriser les connexions depuis des ports non privilégiés).")) : null,
        ].filter(Boolean));
        info = h("div", { class: "set-desc" });
        hint();
        const test = btn("Tester la connexion", async () => {
          test.disabled = true;
          info.textContent = "Test en cours…";
          try { info.textContent = "✔ " + (await api.testStorage(s)); } catch (e) { info.textContent = "✖ " + errMsg(e); }
          test.disabled = false;
        });
        out.push(h("div", { class: "set-row col" }, info, btnRow(test)));
      }
      stBox.replaceChildren(...out.filter(Boolean));
    };
    drawStorage();

    // ---- mise à jour de l'application
    const version = await getVersion().catch(() => "?");
    const updInfo = h("div", { class: "set-desc" }, "Version installée : " + version);
    const updBtns = h("div", { class: "row wrap" });
    const searchUpdate = btn("Rechercher une mise à jour", async () => {
      searchUpdate.disabled = true;
      updInfo.textContent = "Recherche…";
      updBtns.replaceChildren(searchUpdate);
      try {
        const u = await lookupUpdate();
        if (u.available) {
          updInfo.textContent = `Version ${u.latest} disponible (tu as la ${u.current}).`;
          updBtns.replaceChildren(btn("Télécharger", () => downloadUpdate(u), ""), btn("Nouveautés", () => sheet({ title: `Version ${u.latest}`, content: notesEl(u) })), searchUpdate);
        } else updInfo.textContent = `Tu as la dernière version (${u.current}).`;
      } catch (e) { updInfo.textContent = errMsg(e); }
      searchUpdate.disabled = false;
    });
    updBtns.append(searchUpdate);

    // ---- contrôle parental
    const newPin = async (old) => {
      const a = await askPin({ title: "Nouveau code PIN", label: "4 à 8 chiffres" });
      if (!a) return;
      const b = await askPin({ title: "Confirme le code" });
      if (b !== a) return toast("Les deux codes ne correspondent pas");
      try { await api.setPin(old, a); toast("Code PIN enregistré", 1800); mount(); } catch (e) { toast(errMsg(e)); }
    };
    const changePin = async () => {
      const old = pin.set ? await askPin({ title: "Code actuel" }) : "";
      if (pin.set && !old) return;
      if (pin.set) { try { if (!(await api.unlock(old))) return toast("Code incorrect"); } catch (e) { return toast(errMsg(e)); } }
      newPin(old);
    };
    const removePin = async () => {
      const old = await askPin({ title: "Code actuel" });
      if (!old) return;
      try { await api.setPin(old, ""); toast("Code PIN supprimé", 1800); mount(); } catch (e) { toast(errMsg(e)); }
    };
    const hiddenSheet = async () => {
      const body = h("div", { class: "catlist" });
      const layer = sheet({ title: "Éléments masqués", content: body });
      const draw = async () => {
        let list = [];
        try { list = await api.listHidden(); } catch (e) { toast(errMsg(e)); }
        const KIND = { live: "Chaîne", vod: "Film", series: "Série" };
        body.replaceChildren(...(list.length ? list.map((x) =>
          h("div", { class: "cat-row" }, h("span", null, `${x.what === "cat" ? "Catégorie" : KIND[x.kind] || x.kind} · ${x.name}`),
            h("button", { class: "btn ghost sm", onClick: async () => {
              if (x.what === "cat") await api.setCatFlag(x.kind, x.id, "hide", false); else await api.setItemHidden(x.kind, x.id, false);
              app.settingsChanged && app.settingsChanged();
              draw();
            } }, "Restaurer"))) : [h("p", { class: "muted pad" }, "Rien n'est masqué.")]));
      };
      draw();
      return layer;
    };

    // ---- données
    const doExport = async () => {
      try {
        const txt = await api.exportBackup();
        const a = h("a", { href: URL.createObjectURL(new Blob([txt], { type: "application/json" })), download: `iptv-lecteur-sauvegarde-${new Date().toISOString().slice(0, 10)}.json` });
        document.body.append(a);
        a.click();
        a.remove();
        toast("Sauvegarde générée (si rien ne se télécharge, utilise « Copier »)", 3500);
      } catch (e) { toast(errMsg(e)); }
    };
    const doCopy = async () => {
      try { await navigator.clipboard.writeText(await api.exportBackup()); toast("Sauvegarde copiée dans le presse-papiers", 2500); } catch (e) { toast("Copie impossible : " + errMsg(e), 3500); }
    };
    const restore = async (text) => {
      try {
        const n = await api.importBackup(text);
        toast(`Sauvegarde restaurée (${n} profil${n > 1 ? "s" : ""}). Reconnexion…`, 3000);
        setTimeout(() => app.logout(), 600);
      } catch (e) { toast(errMsg(e), 4500); }
    };
    const fileIn = h("input", { type: "file", accept: ".json,application/json", class: "hidden", onChange: async () => {
      const f = fileIn.files?.[0];
      if (f) restore(await f.text());
    } });
    const doPaste = async () => {
      const t = await askText({ title: "Restaurer une sauvegarde", label: "Colle ici le texte complet de la sauvegarde.", placeholder: "{ … }", ok: "Restaurer" });
      if (t) restore(t);
    };

    const p = app.profile || {};
    const exp = expiryInfo(account?.exp_date);
    el.replaceChildren(
      h("h2", { class: "sec" }, "Compte"),
      h("div", { class: "card" },
        h("div", { class: "kv" }, h("span", null, "Profil"), h("b", null, p.name || "—")),
        account ? [
          h("div", { class: "kv" }, h("span", null, "Statut"), h("b", null, account.status || "—")),
          h("div", { class: "kv" }, h("span", null, "Expiration"), h("b", { class: "exp " + exp.cls }, exp.text)),
          h("div", { class: "kv" }, h("span", null, "Connexions"), h("b", null, `${account.active_connections || 0} / ${account.max_connections || "?"}`)),
        ] : null,
        !account && p.kind === "m3u" ? h("div", { class: "kv" }, h("span", null, "Expiration"), h("b", { class: "muted" }, "Non communiquée (playlist M3U)")) : null,
        app.counts ? h("div", { class: "kv" }, h("span", null, "Catalogue"), h("b", null, `${app.counts.live} chaînes · ${app.counts.vod} films · ${app.counts.series} séries`)) : null,
        h("div", { class: "kv" }, h("span", null, "Dernière mise à jour"), h("b", null, fmtWhen(app.fetchedAt)))),
      h("div", { class: "row wrap" },
        btn("Actualiser le catalogue", () => app.reload(true), ""),
        btn("Changer de profil", () => app.logout())),
      h("div", { class: "row wrap" }, btn("Ajouter un profil depuis un autre appareil", () => openProvision((p) => app.connect(p)), "")),

      h("h2", { class: "sec" }, "Catalogue & démarrage"),
      h("div", { class: "card" },
        select("Mise à jour du catalogue", "Fréquence à laquelle la liste des chaînes, films et séries est retéléchargée. L'app l'actualise aussi en arrière-plan quand elle reste ouverte.", "refresh_hours", HOURS, true),
        select("Écran de démarrage", "Onglet affiché après la connexion.", "start_tab", TABS),
        toggle("Connexion automatique au lancement", "Rouvre directement le dernier profil.", "auto_connect")),

      h("h2", { class: "sec" }, "Lecture & stabilité des flux"),
      h("div", { class: "card" },
        select("Format des chaînes en direct", "HLS (m3u8) offre la meilleure réserve de cache ; MPEG-TS ouvre un flux continu direct.", "live_format", [["HLS (m3u8)", "m3u8"], ["MPEG-TS", "ts"]]),
        nativeAvailable() ? select("Lecteur vidéo", "Automatique : lecteur du navigateur, puis lecteur Android si le son ou le flux n'est pas pris en charge (Dolby AC-3 / E-AC-3, MP2…). « Lecteur Android » utilise toujours les décodeurs de l'appareil (recommandé si des chaînes n'ont pas de son). « Navigateur » ne bascule jamais.", "player_backend", [["Automatique (recommandé)", "auto"], ["Lecteur Android (décodeurs de l'appareil)", "android"], ["Navigateur uniquement", "webview"]]) : null,
        select("Moteur HLS", "Automatique bascule tout seul sur le lecteur natif (macOS / Apple) ou MPEG-TS quand une chaîne utilise du son Dolby Digital Plus (E-AC-3, fréquent sur la TNT / DOM-TOM).", "hls_engine", [["Automatique (recommandé)", "auto"], ["Natif système (Dolby E-AC-3)", "native"], ["hls.js uniquement", "hlsjs"]]),
        select("Mémoire tampon (anti-coupure)", "Réserve de vidéo gardée d'avance pour absorber les micro-coupures et les serveurs qui envoient des blocs toutes les 10 s. Équilibré ou Élevé est recommandé si le flux coupe.", "buffer_mode", [["Court (~3 s · zapping rapide)", "low"], ["Équilibré (~12 s · recommandé)", "normal"], ["Élevé (~25 s · anti-coupure)", "high"], ["Maximum (~45 s · connexion difficile)", "max"]]),
        select("Cache mémoire local (proxy)", "Garde les derniers segments vidéo en mémoire vive pour éviter les téléchargements en double et fluidifier le flux.", "proxy_cache_mb", [["Désactivé", 0], ["32 Mo", 32], ["64 Mo (recommandé)", 64], ["128 Mo", 128], ["256 Mo", 256]], true),
        toggle("Pré-chargement anticipé HLS", "Télécharge d'avance le prochain segment en arrière-plan et mémorise le serveur Edge pour accélérer la playlist.", "hls_prefetch"),
        toggle("Reconnexion automatique", "Relance automatiquement la lecture quand le flux coupe ou se fige.", "auto_reconnect"),
        select("Tentatives de reconnexion", "Nombre d'essais automatiques avant d'afficher une erreur.", "reconnect_retries", [["3 essais", 3], ["5 essais", 5], ["8 essais (recommandé)", 8], ["15 essais", 15], ["Continu (toujours reprendre)", 0]], true),
        select("Détection de flux figé", "Délai sans image ni avancement avant de relancer automatiquement le flux.", "stall_timeout_sec", [["10 secondes", 10], ["15 secondes (recommandé)", 15], ["25 secondes", 25], ["40 secondes", 40]], true),
        toggle("Bascule de secours HLS ↔ MPEG-TS", "Si un format échoue ou coupe plusieurs fois d'affilée, essaie automatiquement l'autre format.", "auto_fallback_format"),
        toggle("Afficher l'état du tampon dans le lecteur", "Affiche en direct la réserve de cache (en secondes) et le moteur utilisé en bas du lecteur.", "show_stream_stats"),
        toggle("Épisode suivant automatique", "À la fin d'un épisode, enchaîne le suivant après un décompte de 8 secondes.", "auto_next"),
        h("div", { class: "set-row col" }, h("div", { class: "set-label" }, "User-Agent"), h("div", { class: "set-desc" }, "Certains fournisseurs n'acceptent que certains lecteurs (VLC par défaut)."), ua)),

      h("h2", { class: "sec" }, "Téléchargements"),
      h("div", { class: "card" },
        select("Téléchargements simultanés", "Les téléchargements en plus attendent leur tour. Les enregistrements de chaînes ne comptent pas dans cette limite.", "max_downloads", [["1", 1], ["2", 2], ["3", 3], ["4", 4]], true),
        stBox),

      h("h2", { class: "sec" }, "Guide des programmes"),
      h("div", { class: "card" },
        h("div", { class: "set-row col" }, h("div", { class: "set-label" }, "Mon guide XMLTV (en plus du fournisseur)"), h("div", { class: "set-desc" }, "Facultatif. Le guide du fournisseur (Xtream, ou annoncé par la playlist) est trouvé tout seul. Si tu renseignes ici ton propre guide, par exemple celui de ton serveur maison, les deux sont chargés et fusionnés : le premier est prioritaire, l'autre comble les trous et les chaînes qu'il ne connaît pas. Les chaînes dont l'identifiant ne correspond pas sont rapprochées par leur nom. Si une adresse ne répond pas (par exemple hors de chez toi), l'autre guide reste utilisé."), xml),
        toggle("Mon guide en priorité", "Désactivé : le guide du fournisseur passe d'abord et le tien comble les trous.", "epg_home_first"),
        h("div", { class: "set-row col" }, epgInfo, btnRow(reloadEpg))),

      h("h2", { class: "sec" }, "Contrôle parental"),
      h("div", { class: "card" },
        h("div", { class: "set-row col" },
          h("div", { class: "set-label" }, pin.set ? "Code PIN actif" + (pin.unlocked ? " · déverrouillé" : "") : "Aucun code PIN"),
          h("div", { class: "set-desc" }, "Le code verrouille les catégories de ton choix (appui long sur une catégorie → Verrouiller) et protège l'affichage des catégories adultes."),
          btnRow(
            btn(pin.set ? "Changer le code" : "Définir un code PIN", changePin, ""),
            pin.set ? btn("Supprimer le code", removePin) : null,
            pin.set && !pin.unlocked ? btn("Déverrouiller 30 min", async () => { if (await ensureUnlocked(api, toast)) { app.settingsChanged && app.settingsChanged(); mount(); } }) : null,
            pin.set && pin.unlocked ? btn("Verrouiller maintenant", async () => { await api.lockNow(); app.settingsChanged && app.settingsChanged(); mount(); }) : null)),
        toggle("Masquer les catégories adultes", "Cache les catégories dont le nom l'indique (+18, adult, xxx…). Si tu les affiches et qu'un code PIN existe, elles sont verrouillées.", "hide_adult",
          async (next) => (next || !pin.set || pin.unlocked || (await ensureUnlocked(api, toast, "Code requis pour afficher les catégories adultes")))),
        toggle("Cacher les catégories verrouillées", "Elles n'apparaissent plus dans la liste tant que le code n'a pas été saisi.", "hide_locked"),
        h("div", { class: "set-row" }, h("div", null, h("div", { class: "set-label" }, "Éléments masqués"), h("div", { class: "set-desc" }, "Chaînes, films, séries et catégories que tu as masqués.")), btn("Gérer", hiddenSheet))),

      h("h2", { class: "sec" }, "Interface"),
      h("div", { class: "card" },
        toggle("Aperçu vidéo des chaînes", "Sur grand écran et TV, la chaîne sélectionnée se lit en miniature (sans le son) dans le panneau de droite ; OK ou clic l'ouvre en plein écran. Utilise une connexion du fournisseur pendant l'aperçu.", "live_preview"),
        row("Mode d'affichage", "Automatique détecte Android TV et les grands écrans. TV : menu latéral, navigation à la télécommande.", uiSel, "sel")),

      h("h2", { class: "sec" }, "Application"),
      h("div", { class: "card" },
        toggle("Chercher les mises à jour au lancement", "Une fois par jour, l'app regarde sur GitHub s'il existe une version plus récente (aucune donnée de ton compte n'est envoyée). L'installation reste manuelle.", "check_updates"),
        h("div", { class: "set-row col" }, updInfo, updBtns)),

      h("h2", { class: "sec" }, "Réseau"),
      h("div", { class: "card" },
        toggle("Accepter les certificats invalides", "Pour le serveur IPTV uniquement. À n'activer que si ton serveur HTTPS a un certificat auto-signé.", "accept_invalid_certs")),

      h("h2", { class: "sec" }, "Descriptions & affiches"),
      h("div", { class: "card" },
        h("div", { class: "set-row col" },
          h("div", { class: "set-label" }, "Descriptions & affiches · clé TMDB (facultatif)"),
          h("div", { class: "set-desc" }, "Optionnel. Quand ton fournisseur n'envoie pas de description, l'app en cherche une automatiquement avec le titre : par défaut sur Cinemeta (sans clé, surtout en anglais). Si tu saisis une clé TMDB (gratuite : themoviedb.org → Paramètres → API), elle est utilisée en priorité, en français ; Cinemeta reste le secours. Ordre : TMDB, puis TVDB, puis Cinemeta. Seuls les titres consultés sont envoyés."),
          tm,
          h("div", { class: "row wrap" }, tmTest, tmShow, btn("Effacer", () => { tm.value = ""; tmSave(); }))),
        h("div", { class: "set-row col" },
          h("div", { class: "set-label" }, "Clé TVDB (facultatif)"),
          h("div", { class: "set-desc" }, "Deuxième source, utilisée si TMDB ne trouve rien (thetvdb.com → compte → API). Résumés et titres en français quand ils existent, sans image de fond."),
          tv,
          h("div", { class: "row wrap" }, tvTest, tvShow, btn("Effacer", () => { tv.value = ""; s.tvdb_key = ""; save(); }))),
        h("p", { class: "muted small pad" }, "This product uses the TMDB API but is not endorsed or certified by TMDB.")),

      h("h2", { class: "sec" }, "Données"),
      h("div", { class: "card" },
        h("div", { class: "set-row col" },
          h("div", { class: "set-label" }, "Sauvegarde et restauration"),
          h("div", { class: "set-desc" }, "Profils (avec leurs mots de passe, en clair), réglages, favoris, groupes et historique. Garde ce fichier privé."),
          btnRow(btn("Enregistrer un fichier", doExport, ""), btn("Copier le texte", doCopy), btn("Restaurer un fichier", () => fileIn.click()), btn("Restaurer (coller)", doPaste)),
          fileIn),
        h("div", { class: "set-row col" },
          h("div", { class: "set-label" }, "Nettoyage"),
          btnRow(
            btn("Effacer l'historique de lecture", async () => {
              if (!(await askConfirm({ title: "Effacer l'historique", label: "Effacer l'historique de lecture et les chaînes récentes ?", ok: "Effacer", danger: true }))) return;
              await api.clearHistory(); toast("Historique effacé", 1500); app.settingsChanged && app.settingsChanged();
            }),
            btn("Vider le cache du catalogue", async () => {
              if (!(await askConfirm({ title: "Vider le cache", label: "Vider le cache et retélécharger le catalogue ?", ok: "Vider et actualiser", danger: true }))) return;
              await api.clearCatalogCache(); app.reload(true);
            })))),

      h("p", { class: "muted small pad" }, "IPTV Lecteur ne fournit aucun contenu : utilise uniquement des abonnements dont tu disposes légalement.")
    );
  }

  return { el, mount, refresh: mount, destroy() {} };
}
