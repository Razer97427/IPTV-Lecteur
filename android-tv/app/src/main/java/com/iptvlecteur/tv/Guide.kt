package com.iptvlecteur.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

typealias Progs = Map<String, List<Programme>>

/** Clé d'une chaîne dans le guide : son identifiant, ou « ~id » si le fournisseur n'en donne pas (elle est alors reconnue par son nom). */
val Item.guideKey: String get() = epg.trim().lowercase().ifEmpty { "~$id" }

/** Chaînes à chercher dans un guide : par identifiant, sinon par nom. */
class GuideIndex(live: List<Item>) {
    val keys = live.mapTo(HashSet()) { it.guideKey }
    val byName = HashMap<String, LinkedHashSet<String>>().also { m -> live.forEach { c -> chanName(c.name).let { if (it.isNotEmpty()) m.getOrPut(it) { LinkedHashSet() } += c.guideKey } } }
}

private val COUNTRY = "fr be ch ca uk us de es it pt nl re ar tr ma dz tn sn ci cm pl ro ru gr vip vod tv".split(" ").toSet()
private val NOISE = "hd fhd uhd sd 4k 8k hevc h265 h264 x264 x265 multi vf vo vostfr fr the la le les l de du des d".split(" ").toSet()
private val BRACKETS = Regex("\\([^)]*\\)|\\[[^\\]]*]|\\{[^}]*\\}")
private val WORDS = Regex("[^\\p{L}\\p{N}]+")

/** Nom de chaîne comparable, mêmes règles que l'app Mac/Windows : « FR| Réunion La 1ère HD » et « REUNION 1ERE » donnent la même clé. */
fun chanName(s: String): String {
    var t = norm(s).replace("œ", "oe").replace("+", " plus ").replace(BRACKETS, " ")
    if ('|' in t) t = t.split('|').lastOrNull { it.isNotBlank() } ?: t
    for (sep in listOf(":", " - ")) {
        val i = t.indexOf(sep)
        if (i > 0 && t.substring(0, i).trim() in COUNTRY && t.substring(i + sep.length).isNotBlank()) { t = t.substring(i + sep.length); break }
    }
    return t.split(WORDS).filter { it.isNotEmpty() && it !in NOISE }.joinToString("")
}

/** Ajoute à base les programmes de more qui n'en chevauchent aucun : pas de doublon, seulement les trous. */
fun fillGaps(base: List<Programme>, more: List<Programme>): List<Programme> {
    if (base.isEmpty()) return more
    val add = more.filter { p -> base.none { p.start < it.stop && it.start < p.stop } }
    return if (add.isEmpty()) base else (base + add).sortedBy { it.start }
}

/** Guide TV gardé au-delà de l'écran : le téléchargement (parfois long) continue si on change d'onglet, et ce qui est déjà lu s'affiche. */
object GuideCache {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var turn = 0
    private var last: Triple<Context, Xtream, Catalog>? = null
    private var id by mutableStateOf("")
    private var data by mutableStateOf<Progs>(emptyMap())
    /** Date du guide affiché ; 0 : aucun guide complet. */
    private var at by mutableLongStateOf(0L)
    private var sig = 0
    var status by mutableStateOf(""); private set
    /** Ce que chaque source a apporté. */
    var detail by mutableStateOf(""); private set

    fun of(api: Xtream): Progs = if (id == api.id) data else emptyMap()

    /** Programmes en cours et à venir d'une chaîne, d'après le guide enregistré. */
    fun next(api: Xtream, ch: Item): List<Programme> { val now = System.currentTimeMillis() / 1000; return of(api)[ch.guideKey].orEmpty().filter { it.stop > now } }

    /** À l'ouverture de l'app : met le guide à jour en arrière-plan s'il est trop vieux, sans gêner le démarrage. */
    fun warm(ctx: Context, api: Xtream, live: Catalog) {
        if (last?.second?.id == api.id) return
        last = Triple(ctx.applicationContext, api, live)
        scope.launch { live.ensure(ctx, api, Kind.LIVE); load(ctx, api, live, wait = 15_000) }
    }

    /** Recharge tout de suite, par exemple quand l'adresse de « Mon guide » change. */
    fun reload() { last?.let { (c, a, l) -> load(c, a, l, force = true) } }

    /** Guide gardé sur la télé, puis téléchargé s'il est plus vieux que la fréquence choisie (ou si force). wait : attente avant de télécharger. */
    fun load(ctx: Context, api: Xtream, live: Catalog, force: Boolean = false, wait: Long = 0) {
        val app = ctx.applicationContext
        val same = id == api.id
        if (same && job?.isActive == true && !force && wait > 0) return
        if (same && job?.isActive == true && !force && status.isNotEmpty()) return
        job?.cancel()
        if (!same) { data = emptyMap(); at = 0; status = ""; detail = "" }
        id = api.id
        val me = ++turn
        fun mine() = me == turn
        job = scope.launch {
            val f = File(app.filesDir, "guide_${api.id}.bin")
            try {
                if (at == 0L) withContext(Dispatchers.IO) { runCatching { read(f) }.getOrNull() }?.let { c -> if (c.data.isNotEmpty()) { data = c.data; at = c.at; sig = c.sig; detail = c.detail } }
                val old = at > 0
                val age = System.currentTimeMillis() - at
                val every = Prefs.guideHours * 3600_000L
                val changed = sig != signature()
                val due = !old && !(every == 0L && wait > 0) || old && every > 0 && (age < 0 || age >= every || changed)
                if (!force && !due) { status = stamp(); return@launch }
                delay(wait)
                val all = live.everyItem()
                if (all.isEmpty()) return@launch
                val s = signature()
                val home = Prefs.guideUrl
                status = if (old) "mise à jour…" else "Chargement du guide…"
                val index = withContext(Dispatchers.Default) { GuideIndex(all) }
                val names = buildList { add("Fournisseur"); if (home.isNotEmpty()) add(if (Prefs.guideHomeFirst) 0 else 1, "Mon guide") }
                val got = LinkedHashMap<String, Progs>(); val errs = LinkedHashMap<String, String>()
                for (n in names) {
                    val url = if (n == "Mon guide") home else api.guideUrl
                    try {
                        got[n] = api.xmltv(url, index) { mb, part ->
                            scope.launch { if (mine() && job?.isActive == true) { status = (if (old) "mise à jour… " else "chargement… ") + "${n.lowercase()}, $mb Mo"; if (!old && got.isEmpty()) data = part } }
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { errs[n] = e.message ?: "erreur" }
                }
                val full = got.values.filter { it.isNotEmpty() }
                if (full.isEmpty()) {
                    status = if (old) stamp() + " (mise à jour impossible)" else if (errs.isEmpty()) "Le fournisseur ne propose pas de guide." else "Guide interrompu : " + errs.values.first()
                    detail = errs.entries.joinToString("\n") { "${it.key} : ${it.value}" }
                    return@launch
                }
                // une source en panne : ses anciens programmes restent, en complément
                val parts = if (errs.isNotEmpty() && old) full + listOf(data) else full
                val d = withContext(Dispatchers.Default) { merge(parts) }
                val base = got[names.first()].orEmpty()
                val t = System.currentTimeMillis()
                data = d; at = t; sig = s; status = stamp()
                detail = names.joinToString("\n") { n ->
                    val g = got[n]
                    if (g == null) "$n : ${errs[n]}" else "$n : ${all.count { it.guideKey in g }} chaînes" + if (n != names.first()) ", dont ${all.count { it.guideKey in g && it.guideKey !in base }} qui n'avaient pas de programme" else ""
                }
                val txt = detail
                withContext(Dispatchers.IO) { runCatching { write(f, Saved(t, s, txt, d)) } }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { if (mine()) status = "Guide interrompu : ${e.message ?: "erreur"}" }
        }
    }

    private fun merge(l: List<Progs>): Progs {
        val out = HashMap(l.first())
        for (m in l.drop(1)) for ((k, v) in m) out[k] = fillGaps(out[k].orEmpty(), v)
        return out
    }

    private fun signature() = (Prefs.guideUrl + "|" + (Prefs.guideHomeFirst && Prefs.guideUrl.isNotEmpty())).hashCode()
    private fun stamp() = if (at == 0L) "" else "guide du " + SimpleDateFormat("d MMM à HH:mm", Locale.FRANCE).format(Date(at))

    private class Saved(val at: Long, val sig: Int, val detail: String, val data: Progs)
    private const val VERSION = 2
    private fun write(f: File, s: Saved) {
        val tmp = File(f.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
            o.writeInt(VERSION); o.writeLong(s.at); o.writeInt(s.sig); o.writeUTF(s.detail); o.writeInt(s.data.size)
            s.data.forEach { (ch, l) -> o.writeUTF(ch); o.writeInt(l.size); l.forEach { p -> o.writeUTF(p.title); o.writeLong(p.start); o.writeLong(p.stop) } }
        }
        tmp.renameTo(f)
    }
    /** Copie enregistrée, sans les programmes terminés. */
    private fun read(f: File): Saved? {
        if (!f.exists()) return null
        val now = System.currentTimeMillis() / 1000
        return DataInputStream(f.inputStream().buffered(1 shl 16)).use { i ->
            if (i.readInt() != VERSION) return null
            val t = i.readLong(); val s = i.readInt(); val txt = i.readUTF(); val out = HashMap<String, List<Programme>>()
            repeat(i.readInt()) {
                val ch = i.readUTF()
                val l = List(i.readInt()) { Programme(i.readUTF(), i.readLong(), i.readLong(), "") }.filter { it.stop > now }
                if (l.isNotEmpty()) out[ch] = l
            }
            Saved(t, s, txt, out)
        }
    }
}
