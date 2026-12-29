package com.iptvlecteur.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun Section(title: String, sub: String = "", content: @Composable RowScope.() -> Unit) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        if (sub.isNotEmpty()) Text(sub, color = Muted, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

private val MAIN = listOf(Kind.VOD, Kind.SERIES, Kind.LIVE)

/** État de l'abonnement. */
@Composable
fun AccountRow(api: Xtream) {
    var a by remember { mutableStateOf<Xtream.Account?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(api) { try { a = api.account() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failed = true } }
    val x = a
    val t = when {
        failed -> "Informations indisponibles."
        x == null -> "Chargement…"
        else -> listOfNotNull(
            if (x.status.equals("Active", true)) "Actif" else x.status.ifEmpty { null },
            if (x.expires > 0) "expire le " + SimpleDateFormat("d MMMM yyyy", Locale.FRANCE).format(Date(x.expires * 1000)) else "sans date d'expiration",
            if (x.max > 0) "connexions : ${x.active} / ${x.max}" else null).joinToString("  ·  ")
    }
    Section("Abonnement", t) {}
}

/** Actualisation du catalogue et historique. */
@Composable
fun CatalogRow(api: Xtream, catalogs: Map<Kind, Catalog>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val busy = MAIN.any { catalogs.getValue(it).refreshing }
    val err = MAIN.firstNotNullOfOrNull { catalogs.getValue(it).error }
    val at = MAIN.map { catalogs.getValue(it).updatedAt }.filter { it > 0 }.minOrNull()
    var cleared by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(false) }
    if (ask) ConfirmBox("Effacer l'historique ?", "Les lectures en cours, les épisodes vus et les chaînes récentes seront oubliés. Les favoris sont conservés.", "Effacer", onClose = { ask = false }) { Library.clearHistory(); cleared = true }
    val counts = MAIN.joinToString("  ·  ") { "${catalogs.getValue(it).items.size} ${it.label.lowercase()}" }
    Section("Catalogue", when {
        busy -> "Actualisation en cours…"
        err != null -> "Dernière actualisation impossible : $err"
        at != null -> counts + "\nMis à jour le " + SimpleDateFormat("d MMMM à HH:mm", Locale.FRANCE).format(Date(at)) + ". Actualisé tout seul toutes les 6 heures."
        else -> "Pas encore chargé."
    }) {
        Pill("↻  Actualiser maintenant", false) { if (!busy) MAIN.forEach { k -> scope.launch { catalogs.getValue(k).ensure(ctx, api, k, force = true) } } }
        Pill(if (cleared) "✓ Historique effacé" else "Effacer l'historique", false) { ask = true }
    }
}

/** Masquage des catégories adultes, protégé par un code PIN facultatif. */
@Composable
fun ParentalRow(catalogs: Map<Kind, Catalog>) {
    val scope = rememberCoroutineScope()
    var pad by remember { mutableStateOf("") } // "" | show | remove | new
    fun apply(hide: Boolean) { Prefs.changeHideAdult(hide); scope.launch { MAIN.forEach { catalogs.getValue(it).reapply() } } }
    when (pad) {
        "show" -> PinPad("Code PIN", { Prefs.checkPin(it) }, { pad = "" }) { apply(false) }
        "remove" -> PinPad("Code PIN actuel", { Prefs.checkPin(it) }, { pad = "" }) { Prefs.setPin(null) }
        "new" -> PinPad("Choisis un code à 4 chiffres", { true }, { pad = "" }) { Prefs.setPin(it) }
    }
    Section("Contrôle parental", (if (Prefs.hideAdult) "Les catégories adultes sont masquées partout." else "Les catégories adultes sont visibles.") +
        if (Prefs.hasPin) " Le code PIN est demandé pour les afficher." else " Aucun code PIN.") {
        Pill(if (Prefs.hideAdult) "Afficher les catégories adultes" else "Masquer les catégories adultes", false) {
            if (!Prefs.hideAdult) apply(true) else if (Prefs.hasPin) pad = "show" else apply(false)
        }
        Pill(if (Prefs.hasPin) "Supprimer le code PIN" else "Définir un code PIN", false) { pad = if (Prefs.hasPin) "remove" else "new" }
    }
}

/** Guide TV : fréquence de mise à jour et guide personnel qui complète celui du fournisseur. */
@Composable
fun GuideRow(api: Xtream, live: Catalog) {
    val ctx = LocalContext.current
    var edit by remember { mutableStateOf(false) }
    val s = GuideCache.status
    val state = listOf(s.replaceFirstChar { it.uppercase() }, GuideCache.detail).filter { it.isNotEmpty() }.joinToString("\n")
    Column {
        Section("Guide TV", (if (state.isEmpty()) "" else state + "\n") + "Le guide est gardé sur la télé et se met à jour tout seul à l'ouverture de l'app, en arrière-plan.") {
            listOf(6 to "Toutes les 6 h", 12 to "Toutes les 12 h", 24 to "Une fois par jour", 0 to "À la main").forEach { (v, t) -> Chip(t, Prefs.guideHours == v) { Prefs.changeGuideHours(v) } }
            Pill("↻  Actualiser le guide", false) { GuideCache.load(ctx, api, live, force = true) }
        }
        val url = Prefs.guideUrl
        Section("Mon guide (EPG)", if (url.isEmpty()) "Ajoute l'adresse d'un guide XMLTV (.xml ou .xml.gz) pour les chaînes sans programme. Plus simple à saisir depuis le téléphone, dans « Sauvegarde et téléphone »." else runCatching { java.net.URI(url).host }.getOrNull() ?: "Adresse enregistrée") {
            Pill(if (url.isEmpty()) "Ajouter mon guide" else "Modifier l'adresse", false) { edit = true }
            if (url.isNotEmpty()) {
                Chip("Combler les trous", !Prefs.guideHomeFirst) { if (Prefs.guideHomeFirst) { Prefs.changeGuide(url, false); GuideCache.reload() } }
                Chip("Mon guide d'abord", Prefs.guideHomeFirst) { if (!Prefs.guideHomeFirst) { Prefs.changeGuide(url, true); GuideCache.reload() } }
                Pill("✕  Retirer", false) { Prefs.changeGuide("", false); GuideCache.reload() }
            }
        }
    }
    if (edit) NameBox("Adresse de mon guide (XMLTV)", Prefs.guideUrl.ifEmpty { "http://" }, { edit = false }, max = 500, address = true) { t -> Prefs.changeGuide(t, Prefs.guideHomeFirst); GuideCache.reload() }
}

@Composable
fun PlaybackRow() {
    Column {
        Section("Langue audio préférée") {
            listOf("fr" to "Français", "en" to "Anglais", "" to "Celle du flux").forEach { (v, t) -> Chip(t, Prefs.audio == v) { Prefs.changeAudio(v) } }
        }
        Section("Sous-titres par défaut") {
            listOf("" to "Désactivés", "fr" to "Français", "en" to "Anglais").forEach { (v, t) -> Chip(t, Prefs.sub == v) { Prefs.changeSub(v) } }
        }
        Section("Taille des sous-titres") {
            listOf(75 to "Petite", 100 to "Normale", 130 to "Grande", 170 to "Très grande").forEach { (v, t) -> Chip(t, Prefs.subSize == v) { Prefs.changeSubSize(v) } }
        }
        Section("Avance de lecture", "Plus grande : moins de coupures si la connexion est irrégulière, mais un démarrage plus lent.") {
            listOf(15 to "Courte", 50 to "Normale", 120 to "Longue").forEach { (v, t) -> Chip(t, Prefs.buffer == v) { Prefs.changeBuffer(v) } }
        }
        Section("Format des chaînes en direct", "Si une chaîne coupe ou ne démarre pas, essaie l'autre format.") {
            Chip("HLS (m3u8)", !Prefs.liveTs) { Prefs.changeLiveTs(false) }
            Chip("MPEG-TS", Prefs.liveTs) { Prefs.changeLiveTs(true) }
        }
    }
}

@Composable
fun AndroidHomeRow() {
    Section("Écran d'accueil de la télé", "Afficher les films et séries en cours dans la rangée « À suivre » d'Android TV.") {
        Chip("Afficher", Prefs.watchNext) { Prefs.changeWatchNext(true) }
        Chip("Ne pas afficher", !Prefs.watchNext) { Prefs.changeWatchNext(false) }
    }
}

/** Sauvegarde sur le partage réseau ou depuis un téléphone. */
@Composable
fun BackupRow(catalogs: Map<Kind, Catalog>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var phone by remember { mutableStateOf(false) }
    if (phone) PhoneDialog { phone = false; scope.launch { MAIN.forEach { catalogs.getValue(it).reapply() } } }
    fun net(f: suspend (RemoteStore) -> String) {
        if (busy) return
        val cfg = StoreCfg.load(ctx)
        if (!cfg.remote || cfg.host.isBlank()) { msg = "Règle d'abord un partage NFS ou SMB (plus bas), ou passe par le téléphone."; return }
        busy = true; msg = "En cours…"
        scope.launch {
            msg = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RemoteStore(cfg).use { f(it) } } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { "Échec : ${e.message ?: e.javaClass.simpleName}" }
            busy = false
        }
    }
    Section("Sauvegarde et téléphone", msg.ifEmpty { "Profils, favoris, historique et réglages. Les mots de passe ne sont pas dans la sauvegarde." }) {
        Pill("📱  Utiliser le téléphone", true) { phone = true }
        Pill("Sauvegarder sur le partage", false) {
            val data = Backup.export(ctx).toByteArray()
            net { s -> s.mkdirs(); s.writer(Backup.FILE, 0).use { it.write(data, 0, data.size) }; if (s.size(Backup.FILE) == data.size.toLong()) "Sauvegarde enregistrée sur le partage." else error("fichier incomplet") }
        }
        Pill("Restaurer du partage", false) {
            net { s ->
                if (s.size(Backup.FILE) < 0) error("aucune sauvegarde sur le partage")
                val t = s.reader(Backup.FILE, 0).use { r -> val o = java.io.ByteArrayOutputStream(); val b = ByteArray(32768); val size = s.size(Backup.FILE); while (o.size() < size) { val n = r.read(b, 0, b.size); if (n <= 0) break; o.write(b, 0, n) }; o.toString("UTF-8") }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { Backup.import(ctx, t).also { MAIN.forEach { catalogs.getValue(it).reapply() } } }
            }
        }
    }
}

@Composable
fun ConfirmBox(title: String, text: String, ok: String, onClose: () -> Unit, onOk: () -> Unit) {
    val f = remember { FocusRequester() }
    Dialog(onDismissRequest = onClose) {
        LaunchedEffect(Unit) { delay(60); runCatching { f.requestFocus() } }
        Column(Modifier.background(Sheet, RoundedCornerShape(14.dp)).padding(26.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(text, color = Muted, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.focusRequester(f)) { Pill("Annuler", false, onClose) }
                Pill(ok, true) { onClose(); onOk() }
            }
        }
    }
}

/** Clavier à chiffres utilisable à la télécommande. check : le code est-il le bon ? */
@Composable
fun PinPad(title: String, check: (String) -> Boolean, onClose: () -> Unit, onOk: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    val f = remember { FocusRequester() }
    fun press(c: Char) {
        wrong = false
        code += c
        if (code.length == 4) { if (check(code)) { onOk(code); onClose() } else { wrong = true; code = "" } }
    }
    Dialog(onDismissRequest = onClose) {
        LaunchedEffect(Unit) { delay(60); runCatching { f.requestFocus() } }
        // les touches chiffres de la télécommande marchent aussi
        val digits = Modifier.onPreviewKeyEvent { e ->
            val n = e.nativeKeyEvent
            val c = when (n.keyCode) { in 7..16 -> '0' + (n.keyCode - 7); in 144..153 -> '0' + (n.keyCode - 144); else -> null }
            if (c != null && n.action == android.view.KeyEvent.ACTION_DOWN && n.repeatCount == 0) press(c)
            c != null
        }
        Column(digits.background(Sheet, RoundedCornerShape(14.dp)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(if (wrong) "Code incorrect" else "●".repeat(code.length) + "○".repeat(4 - code.length), color = if (wrong) Color(0xFFFFB4AB) else Accent, fontSize = 20.sp, letterSpacing = if (wrong) 0.sp else 6.sp)
            for (r in listOf("123", "456", "789", "✕0⌫")) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                r.forEach { c ->
                    Box((if (c == '5') Modifier.focusRequester(f) else Modifier).size(62.dp, 44.dp).background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp)) {
                        when (c) { '✕' -> onClose(); '⌫' -> code = code.dropLast(1); else -> press(c) }
                    }, contentAlignment = Alignment.Center) { IconText(c.toString(), Color.White, 18) }
                }
            }
        }
    }
}
