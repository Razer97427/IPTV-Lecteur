import logoUrl from "../logo.png";
import { api } from "../api.js";
import { h, icon, toast, errMsg, debounce } from "../util.js";
import { askConfirm } from "../dialogs.js";
import { openProvision } from "./provision.js";

const hostOf = (p) => {
  if (p.kind === "m3u") return "Playlist M3U";
  try { return new URL(p.server).host; } catch { return p.server; }
};

/** Écran des profils + formulaire de connexion. ctx.connect(profile) lance la connexion. */
export async function renderLogin(root, ctx) {
  root.replaceChildren();
  const profiles = await api.listProfiles();
  const settings = await api.getSettings();

  const screen = h("div", { class: "login" });
  root.append(screen);

  const header = h(
    "div",
    { class: "login-head" },
    h("div", { class: "brand" }, h("img", { class: "brand-logo", src: logoUrl, alt: "" }), h("div", null, h("h1", null, "IPTV Lecteur"), h("p", null, "Xtream Codes · Playlist M3U"))),
  );

  function list() {
    screen.replaceChildren(header);
    if (profiles.length) {
      screen.append(h("h2", { class: "sec" }, "Mes profils"));
      profiles.forEach((p) => {
        screen.append(
          h(
            "div",
            { class: "profile", tabindex: "0", onClick: () => ctx.connect(p) },
            h("div", { class: "pf-ico" }, icon(p.kind === "m3u" ? "film" : "tv", 22)),
            h("div", { class: "pf-main" }, h("div", { class: "pf-name" }, p.name), h("div", { class: "pf-sub" }, hostOf(p) + (p.kind === "xtream" ? " · " + p.username : ""))),
            h("button", { class: "icon-btn", onClick: (e) => { e.stopPropagation(); form(p); } }, icon("settings", 18)),
            h("button", { class: "icon-btn", onClick: async (e) => {
              e.stopPropagation();
              if (!(await askConfirm({ title: "Supprimer le profil", label: `Supprimer le profil « ${p.name} » ?`, ok: "Supprimer", danger: true }))) return;
              try {
                await api.deleteProfile(p.id);
                profiles.splice(profiles.indexOf(p), 1);
                list();
              } catch (err) {
                toast(errMsg(err));
              }
            } }, icon("trash", 18))
          )
        );
      });
    } else {
      screen.append(h("div", { class: "empty" }, h("p", null, "Aucun profil pour l'instant."), h("p", { class: "muted" }, "Ajoute ton abonnement IPTV pour commencer.")));
    }
    screen.append(h("button", { class: "btn big", onClick: () => form(null) }, "+ Ajouter un profil"));
    // le profil reçu s'ouvre tout seul (la connexion affiche sa progression)
    screen.append(h("button", { class: "btn ghost big", onClick: () => openProvision((p) => ctx.connect(p)) }, "Configurer depuis un autre appareil"));
  }

  function form(existing) {
    let kind = existing?.kind || "xtream";
    const f = {
      name: h("input", { placeholder: "Ex. Maison, Abonnement 1…", value: existing?.name || "", autocomplete: "off" }),
      server: h("input", { placeholder: "http://serveur.exemple:8080", value: existing?.server || "", autocapitalize: "off", autocorrect: "off", spellcheck: "false", inputmode: "url" }),
      username: h("input", { placeholder: "Identifiant", value: existing?.username || "", autocapitalize: "off", autocorrect: "off", spellcheck: "false" }),
      password: h("input", { placeholder: "Mot de passe", value: existing?.password || "", type: "password", autocapitalize: "off", autocorrect: "off", spellcheck: "false" }),
      url: h("input", { placeholder: "https://…/playlist.m3u", value: existing?.url || "", autocapitalize: "off", autocorrect: "off", spellcheck: "false", inputmode: "url" }),
      ua: h("input", { placeholder: "Par défaut : " + settings.user_agent, value: existing?.user_agent || "", autocapitalize: "off", spellcheck: "false" }),
    };
    const field = (label, input, extra) => h("label", { class: "field" }, h("span", null, label), input, extra);
    const xt = h("div", null, field("Serveur", f.server), field("Identifiant", f.username), field("Mot de passe", f.password, h("button", { type: "button", class: "link", onClick: () => (f.password.type = f.password.type === "password" ? "text" : "password") }, "Afficher / masquer")));
    const m3 = h("div", null, field("URL de la playlist", f.url));
    const hint = h("div", { class: "hint hidden" });
    m3.append(hint);
    const adv = h("details", { class: "adv" }, h("summary", null, "Options avancées"), field("User-Agent (si ton fournisseur l'exige)", f.ua));
    const seg = h("div", { class: "seg" });
    const body = h("div");

    const setKind = (k) => {
      kind = k;
      seg.replaceChildren(
        h("button", { class: kind === "xtream" ? "on" : "", onClick: () => setKind("xtream") }, "Xtream Codes"),
        h("button", { class: kind === "m3u" ? "on" : "", onClick: () => setKind("m3u") }, "Lien M3U")
      );
      xt.classList.toggle("hidden", kind !== "xtream");
      m3.classList.toggle("hidden", kind !== "m3u");
    };
    setKind(kind);

    // Détecte un lien get.php?username=…&password=… collé en mode M3U
    f.url.addEventListener("input", debounce(async () => {
      const p = await api.parseM3uLink(f.url.value);
      if (p) {
        hint.classList.remove("hidden");
        hint.replaceChildren(
          "Ce lien contient des identifiants Xtream. ",
          h("button", { class: "link", onClick: () => {
            f.server.value = p.server; f.username.value = p.username; f.password.value = p.password;
            if (!f.name.value) f.name.value = new URL(p.server).host;
            setKind("xtream");
          } }, "Utiliser le mode Xtream (recommandé : films, séries, guide)")
        );
      } else hint.classList.add("hidden");
    }, 300));

    const save = async (connectAfter) => {
      const p = {
        id: existing?.id || "",
        name: f.name.value.trim() || (kind === "xtream" ? hostOf({ kind, server: f.server.value }) : "Ma playlist"),
        kind,
        server: f.server.value.trim(),
        username: f.username.value.trim(),
        password: f.password.value,
        url: f.url.value.trim(),
        user_agent: f.ua.value.trim(),
      };
      try {
        const saved = await api.saveProfile(p);
        if (connectAfter) ctx.connect(saved);
        else { renderLogin(root, ctx); }
      } catch (e) {
        toast(errMsg(e), 4000);
      }
    };

    screen.replaceChildren(
      header,
      h("div", { class: "row between" }, h("h2", { class: "sec" }, existing ? "Modifier le profil" : "Nouveau profil"), h("button", { class: "icon-btn", onClick: () => renderLogin(root, ctx) }, icon("close", 20))),
      seg,
      field("Nom du profil", f.name),
      xt,
      m3,
      adv,
      h("button", { class: "btn big", onClick: () => save(true) }, "Enregistrer et se connecter"),
      h("button", { class: "btn ghost", onClick: () => save(false) }, "Enregistrer seulement")
    );
  }

  list();
  return { profiles, settings };
}
