import { api, on } from "../api.js";
import { h, toast, errMsg } from "../util.js";
import { sheet } from "../nav.js";

/**
 * « Configurer depuis un autre appareil » : l'appli ouvre une page sur le réseau local (QR code + adresse).
 * Un téléphone ou un PC du même réseau y saisit un profil Xtream / M3U, qui arrive ici.
 * Dès qu'un profil arrive, l'écran se ferme et `onAdded({ id, name, updated })` est appelé (en général : ouvrir le profil).
 * La page locale se ferme avec l'écran (ou au bout de 10 minutes).
 */
export async function openProvision(onAdded) {
  let closed = false;
  let received = false;
  let timer = 0;
  const unlisten = [];
  const qr = h("div", { class: "qr hidden" });
  const url = h("div", { class: "prov-url" });
  const others = h("div", { class: "muted small" });
  const status = h("div", { class: "hint" }, "Préparation…");
  const timeLeft = h("div", { class: "muted small prov-left" });
  const copyBtn = h("button", { class: "link hidden", onClick: async () => {
    try { await navigator.clipboard.writeText(url.textContent); toast("Adresse copiée", 1500); } catch { toast("Copie impossible", 2000); }
  } }, "Copier l'adresse");

  const content = h("div", { class: "prov" },
    h("ol", { class: "prov-steps" },
      h("li", null, "Sur ton téléphone ou ton PC, connecté au même Wi-Fi que cet appareil, scanne le code ou tape l'adresse."),
      h("li", null, "Remplis le formulaire (Xtream Codes ou lien M3U) et envoie."),
      h("li", null, "Le profil apparaît ici tout de suite.")),
    qr, url, copyBtn, others, status, timeLeft,
    h("p", { class: "muted small" }, "L'échange reste sur ton réseau local, sans chiffrement : à faire sur un réseau de confiance. La page se ferme quand tu quittes cet écran. Si rien ne se charge, vérifie que le pare-feu autorise l'application sur les réseaux privés."));

  const layer = sheet({
    title: "Configurer depuis un autre appareil",
    content,
    onClose: () => {
      closed = true;
      clearInterval(timer);
      unlisten.forEach((u) => u());
      api.provisionStop().catch(() => {});
    },
  });

  unlisten.push(await on("profile-added", (p) => {
    if (received || closed) return;
    received = true;
    clearInterval(timer);
    timeLeft.textContent = "";
    status.className = "hint ok";
    status.textContent = `✔ Profil « ${p.name} » ${p.updated ? "mis à jour" : "reçu"} · ouverture en cours…`;
    // on laisse lire le message une seconde, puis on ferme l'écran et on ouvre le profil
    setTimeout(() => {
      layer.close();
      onAdded && onAdded(p);
    }, 1000);
  }));
  unlisten.push(await on("provision-ended", () => {
    if (closed) return;
    clearInterval(timer);
    status.className = "hint err";
    status.textContent = "Session terminée (10 minutes). Ferme puis rouvre cet écran pour recommencer.";
    qr.classList.add("hidden");
    timeLeft.textContent = "";
  }));

  try {
    const info = await api.provisionStart();
    if (closed) { api.provisionStop().catch(() => {}); return; }
    qr.innerHTML = info.qr; // SVG généré par l'appli
    qr.classList.remove("hidden");
    url.textContent = info.url;
    copyBtn.classList.remove("hidden");
    if (info.others.length) others.textContent = "Si l'adresse ne répond pas, essaie : " + info.others.join(" · ");
    status.textContent = "En attente d'un envoi…";
    let left = info.expires_in;
    const tick = () => { timeLeft.textContent = left > 0 ? `Valable encore ${Math.floor(left / 60)} min ${String(left % 60).padStart(2, "0")} s` : ""; left--; };
    tick();
    timer = setInterval(tick, 1000);
  } catch (e) {
    status.className = "hint err";
    status.textContent = errMsg(e);
  }
}
