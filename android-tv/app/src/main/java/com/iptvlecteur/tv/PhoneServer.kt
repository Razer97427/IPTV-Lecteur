package com.iptvlecteur.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Petite page web servie par la télé, le temps que l'écran « téléphone » est ouvert.
 * L'adresse contient un jeton aléatoire : sans le QR code, un autre appareil du réseau ne peut rien envoyer.
 * La page n'affiche jamais les identifiants déjà enregistrés.
 */
class PhoneServer(private val ctx: Context, private val onMsg: (String) -> Unit) {
    private val token = java.security.SecureRandom().let { r -> (1..16).map { "abcdefghjkmnpqrstuvwxyz23456789"[r.nextInt(31)] }.joinToString("") }
    private var sock: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())

    fun start(): String? {
        val ip = localIp() ?: return null
        val s = ServerSocket(0, 5, ip); sock = s
        Thread({ while (!s.isClosed) { val c = try { s.accept() } catch (e: Exception) { break }; runCatching { c.use(::handle) } } }, "phone").apply { isDaemon = true }.start()
        return "http://${ip.hostAddress}:${s.localPort}/$token"
    }
    fun stop() { runCatching { sock?.close() } }

    private fun localIp(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.sortedBy { if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    /** Les réglages sont des états Compose : on les modifie sur le fil principal, et on attend le résultat. */
    private fun <T> onMain(f: () -> T): T {
        var r: Result<T>? = null; val l = CountDownLatch(1)
        main.post { r = runCatching(f); l.countDown() }
        l.await(10, TimeUnit.SECONDS)
        return (r ?: error("La télé ne répond pas")).getOrThrow()
    }

    private fun handle(c: Socket) {
        c.soTimeout = 10_000
        val ins = c.getInputStream().buffered()
        fun line(): String { val b = java.io.ByteArrayOutputStream(); while (b.size() < 8192) { val x = ins.read(); if (x < 0 || x == 10) break; if (x != 13) b.write(x) }; return b.toString("UTF-8") }
        val req = line().split(" "); if (req.size < 2) return
        var len = 0
        for (n in 0..100) { val h = line(); if (h.isEmpty()) break; if (h.startsWith("content-length:", true)) len = h.substringAfter(":").trim().toIntOrNull() ?: 0 }
        val path = req[1].substringBefore("?").trimEnd('/')
        fun reply(code: String, type: String, body: String, extra: String = "") {
            val b = body.toByteArray()
            c.getOutputStream().apply { write("HTTP/1.1 $code\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n$extra\r\n".toByteArray()); write(b); flush() }
        }
        if (path != "/$token" && !path.startsWith("/$token/")) { reply("404 Not Found", "text/plain", "Scanne de nouveau le QR code."); return }
        if (len > 8 shl 20) { reply("413 Payload Too Large", "text/plain", "Fichier trop gros."); return }
        val body = ByteArray(len); var got = 0
        while (got < len) { val n = ins.read(body, got, len - got); if (n < 0) break; got += n }
        val text = String(body, 0, got, Charsets.UTF_8)
        val act = path.removePrefix("/$token").trim('/')
        if (req[0] == "GET") {
            when (act) {
                "" -> reply("200 OK", "text/html", page())
                "sauvegarde" -> reply("200 OK", "application/json", onMain { Backup.export(ctx) }, "Content-Disposition: attachment; filename=\"${Backup.FILE}\"\r\n")
                else -> reply("404 Not Found", "text/plain", "Page inconnue")
            }
            return
        }
        val msg = try {
            val f = if (act == "restaurer") emptyMap() else text.split("&").filter { "=" in it }.associate { URLDecoder.decode(it.substringBefore("="), "UTF-8") to URLDecoder.decode(it.substringAfter("="), "UTF-8").trim() }
            when (act) {
                "profil" -> {
                    val x = Profile("", f["name"].orEmpty().ifEmpty { "Principal" }.take(20), f["server"].orEmpty(), f["user"].orEmpty(), f["pass"].orEmpty())
                    if (!x.ready) error("Remplis le serveur, l'identifiant et le mot de passe")
                    runBlocking { x.api().login() }
                    onMain {
                        // un profil restauré attend peut-être seulement son mot de passe
                        val wait = Profiles.list.filter { it.server == x.server && it.user == x.user && it.pass.isEmpty() }
                        if (wait.isNotEmpty()) wait.forEach { Profiles.put(it.copy(pass = x.pass)) } else Profiles.put(x.copy(id = Profiles.newId()))
                    }
                    "Profil « ${x.name} » ajouté"
                }
                "stockage" -> {
                    val cfg = StoreCfg(if (f["store"] == "smb") "smb" else "nfs", f["host"].orEmpty(), f["share"].orEmpty(), f["dir"].orEmpty().ifEmpty { "IPTV Lecteur" }, f["user"].orEmpty(), f["pass"].orEmpty())
                    if (cfg.host.isEmpty() || cfg.share.isEmpty()) error("Remplis l'adresse et le partage")
                    RemoteStore(cfg).use { it.test() }
                    onMain { cfg.save(StoreCfg.prefs(ctx)); StoreCfg.rev.intValue++ }
                    "Stockage réseau enregistré, test réussi"
                }
                "guide" -> {
                    val u = f["url"].orEmpty()
                    if (!isWebUrl(u)) error("L'adresse doit commencer par http:// ou https://")
                    onMain { Prefs.changeGuide(u, f["order"] == "first"); GuideCache.reload() }
                    "Guide enregistré : la télé le télécharge"
                }
                "restaurer" -> onMain { Backup.import(ctx, text) }
                else -> error("Action inconnue")
            }
        } catch (e: Throwable) { reply("400 Bad Request", "text/plain", e.message ?: "Échec"); return }
        main.post { onMsg(msg) }
        reply("200 OK", "text/plain", msg)
    }

    private fun page() = """<!doctype html><html lang="fr"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>IPTV Lecteur TV</title>
<style>body{font:16px system-ui;background:#0b0b0d;color:#fff;max-width:520px;margin:auto;padding:20px}h1{font-size:22px}details{background:#1b1b1f;border-radius:14px;padding:14px 16px;margin:12px 0}summary{font-weight:600;font-size:17px}label{display:block;margin:12px 0 4px;color:#a1a1aa;font-size:14px}input,select{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #3a3a40;background:#0b0b0d;color:#fff;font-size:16px}button,a.b{display:block;width:100%;box-sizing:border-box;text-align:center;margin-top:16px;padding:14px;border:0;border-radius:10px;background:#f4f4f5;color:#111113;font-size:16px;font-weight:600;text-decoration:none}.m{margin-top:10px;color:#9be8a8}.e{color:#ffb4ab}p{color:#a1a1aa;font-size:14px}</style>
<h1>IPTV Lecteur TV</h1>
<details open><summary>Ajouter un profil</summary><form data-a="profil"><label>Nom</label><input name="name" placeholder="Salon"><label>Serveur</label><input name="server" type="url" autocapitalize="off" placeholder="http://hote:port"><label>Identifiant</label><input name="user" autocapitalize="off" autocorrect="off"><label>Mot de passe</label><input name="pass" type="password"><button>Vérifier et ajouter</button><div class="m"></div></form></details>
<details><summary>Stockage réseau (NFS ou SMB)</summary><form data-a="stockage"><label>Type</label><select name="store"><option value="nfs">NFS</option><option value="smb">SMB (Windows, NAS)</option></select><label>Adresse du serveur</label><input name="host" autocapitalize="off" placeholder="192.168.1.10"><label>Dossier exporté (NFS) ou nom du partage (SMB)</label><input name="share" autocapitalize="off" placeholder="/volume1/media"><label>Sous-dossier</label><input name="dir" value="IPTV Lecteur"><label>Utilisateur (NFS : uid:gid, ex. 0:0)</label><input name="user" autocapitalize="off"><label>Mot de passe (SMB)</label><input name="pass" type="password"><button>Tester et enregistrer</button><div class="m"></div></form></details>
<details><summary>Mon guide TV (EPG)</summary><form data-a="guide"><p>Il complète le guide du fournisseur pour les chaînes sans programme.</p><label>Adresse XMLTV (.xml ou .xml.gz)</label><input name="url" type="url" autocapitalize="off" placeholder="http://…/guide.xml"><label>Ordre</label><select name="order"><option value="fill">Combler les trous</option><option value="first">Mon guide d'abord</option></select><button>Enregistrer</button><div class="m"></div></form></details>
<details><summary>Sauvegarde</summary><p>Profils, favoris, historique et réglages. Les mots de passe ne sont pas dans le fichier.</p><a class="b" href="/$token/sauvegarde">Télécharger la sauvegarde</a><form data-a="restaurer"><label>Restaurer un fichier (rien n'est effacé)</label><input type="file" accept=".json,application/json"><button>Restaurer</button><div class="m"></div></form></details>
<script>document.querySelectorAll("form").forEach(f=>f.onsubmit=async e=>{e.preventDefault();const m=f.querySelector(".m"),b=f.querySelector("button");m.className="m";m.textContent="En cours…";b.disabled=true;try{let body;if(f.dataset.a=="restaurer"){const x=f.querySelector("input").files[0];if(!x)throw Error("Choisis un fichier");body=await x.text()}else body=new URLSearchParams(new FormData(f)).toString();const r=await fetch("/$token/"+f.dataset.a,{method:"POST",body});m.textContent=await r.text();if(!r.ok)m.className="m e"}catch(x){m.className="m e";m.textContent=x.message||"La télé ne répond plus : garde le QR code affiché"}b.disabled=false})</script></html>"""
}

/** QR code à scanner. Le serveur ne vit que pendant l'affichage. */
@Composable
fun PhoneDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val f = remember { FocusRequester() }
    DisposableEffect(Unit) {
        val s = PhoneServer(ctx.applicationContext) { msg = it }
        url = runCatching { s.start() }.getOrNull() ?: "-"
        onDispose { s.stop() }
    }
    TvDialog(onClose) {
        LaunchedEffect(Unit) { delay(60); runCatching { f.requestFocus() } }
        Row(Modifier.background(Sheet, RoundedCornerShape(14.dp)).padding(28.dp), horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) {
            if (url.startsWith("http")) {
                val q = remember(url) { QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0) }
                Canvas(Modifier.size(230.dp).background(Color.White, RoundedCornerShape(12.dp)).padding(10.dp)) {
                    val c = size.width / q.width
                    for (y in 0 until q.height) for (x in 0 until q.width) if (q.get(x, y)) drawRect(Color.Black, Offset(x * c, y * c), Size(c + .5f, c + .5f))
                }
            }
            Column(Modifier.width(360.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Configurer depuis le téléphone", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(if (url == "-") "La télé n'est pas connectée à un réseau local." else "Connecte le téléphone au même Wi-Fi que la télé, puis scanne ce code avec l'appareil photo. Tu pourras ajouter un profil, ton guide TV, régler le stockage réseau et sauvegarder ou restaurer tes favoris.", color = Muted, fontSize = 14.sp)
                if (url.startsWith("http")) Text("Garde cet écran ouvert pendant la saisie. N'utilise que ton propre Wi-Fi : la page n'est pas chiffrée.", color = Muted, fontSize = 12.sp)
                if (msg.isNotEmpty()) IconText("✓ $msg", Color(0xFF9BE8A8), 15)
                Box(Modifier.focusRequester(f)) { Pill("Terminé", true, onClose) }
            }
        }
    }
}
