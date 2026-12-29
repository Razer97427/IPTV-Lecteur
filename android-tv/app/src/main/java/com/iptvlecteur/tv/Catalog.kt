package com.iptvlecteur.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

private val MARKS = Regex("\\p{Mn}+")
private val TAGS = Regex("\\[[^\\]]*]|\\([^)]*\\)")
private val YEAR_END = Regex("\\s*-\\s*(19|20)\\d\\d\\s*$")

/** Minuscules sans accents, pour chercher « epee » et trouver « Épée ». */
fun norm(t: String): String = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD).replace(MARKS, "").lowercase()

/** « FR| Titre - 2026 [4K] » → « Titre ». */
fun cleanTitle(t: String): String = t.substringAfter("| ", t).replace(TAGS, " ").trim().replace(YEAR_END, "").trim().ifEmpty { t }

enum class Sort(val label: String) { DEFAULT("Ordre d'origine"), ADDED("Ajouts récents"), RATING("Mieux notés"), NAME("A → Z") }

/**
 * Catalogue d'un onglet. Il est gardé sur le disque : l'app s'ouvre tout de suite avec la dernière version
 * connue, puis la met à jour en arrière-plan si elle a plus de 6 h.
 */
class Catalog {
    var items by mutableStateOf<List<Item>>(emptyList())
    private var keys: List<String> = emptyList()
    var cats by mutableStateOf<List<Category>>(emptyList())
    var cat by mutableStateOf("")
    var query by mutableStateOf("")
    var sort by mutableStateOf(Sort.DEFAULT)
    var loaded by mutableStateOf(false)
    var refreshing by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var updatedAt by mutableStateOf(0L)
    var focusIndex = 0
    var kind = Kind.VOD; private set
    /** Catégories masquées par l'utilisateur (pas celles du contrôle parental), pour pouvoir les réafficher. */
    var hiddenCats by mutableStateOf<List<Category>>(emptyList())

    private class Data(val cats: List<Category>, val items: List<Item>, val at: Long)
    private var data: Data? = null
    private var hidden: Set<String> = emptySet()
    private val lock = Mutex()
    private var generation = 0

    /** Vrai si l'élément appartient à une catégorie masquée (contenu adulte). */
    fun isHidden(i: Item) = i.cat in hidden

    fun visible(): List<Item> {
        val q = norm(query.trim())
        val out = if (cat.isEmpty() && q.isEmpty()) items else {
            val l = ArrayList<Item>()
            for (i in items.indices) {
                val it = items[i]
                if ((cat.isEmpty() || it.cat == cat) && (q.isEmpty() || keys[i].contains(q))) l += it
            }
            l
        }
        return when (sort) {
            Sort.DEFAULT -> out
            Sort.ADDED -> out.sortedByDescending { it.added }
            Sort.RATING -> out.sortedByDescending { it.rating }
            Sort.NAME -> out.sortedBy { cleanTitle(it.name).lowercase() }
        }
    }

    fun search(q: String, max: Int): List<Item> {
        val n = norm(q.trim()); if (n.isEmpty()) return emptyList()
        val out = ArrayList<Item>()
        for (i in items.indices) if (keys[i].contains(n)) { out += items[i]; if (out.size >= max) break }
        return out
    }

    /** Charge le catalogue (disque puis serveur). Le travail continue même si on change d'onglet. */
    suspend fun ensure(ctx: Context, api: Xtream, kind: Kind, force: Boolean = false) {
        if (loaded && !force) return
        val gen = generation
        scope.async { lock.withLock { if (gen == generation && (!loaded || force)) load(ctx.applicationContext, api, kind, force, gen) } }.await()
    }

    private suspend fun load(ctx: Context, api: Xtream, kind: Kind, force: Boolean, gen: Int) {
        error = null
        this.kind = kind
        val file = File(ctx.filesDir, "cat_${api.id}_${kind.name}.bin")
        if (!force) withContext(Dispatchers.IO) { runCatching { read(file) }.getOrNull() }?.let { if (gen == generation) show(it, gen) }
        if (!force && loaded && System.currentTimeMillis() - updatedAt < 6 * 3600_000L) return
        refreshing = true
        try {
            val d = Data(api.categories(kind), api.items(kind), System.currentTimeMillis())
            if (gen != generation) return
            // une réponse vide alors qu'on avait un catalogue : le serveur a un souci, on garde l'ancien
            if (d.items.isEmpty() && items.isNotEmpty()) { error = "Le serveur a renvoyé un catalogue vide"; return }
            show(d, gen)
            withContext(Dispatchers.IO) { runCatching { write(file, d) } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Erreur" } finally { refreshing = false }
    }

    private suspend fun show(d: Data, gen: Int) {
        val hide = Prefs.hideAdult
        class View(val hidden: Set<String>, val cats: List<Category>, val items: List<Item>, val keys: List<String>, val mine: List<Category>)
        val k = kind; val pins = Library.pins.keys.toSet(); val masked = Library.hiddenCats.keys.toSet()
        val v = withContext(Dispatchers.Default) {
            val adult = if (hide) d.cats.filter { isAdult(it.name) }.map { it.id }.toHashSet() else emptySet<String>()
            val mine = d.cats.filter { it.id !in adult && "${k.name}:${it.id}" in masked }
            val h = adult + mine.map { it.id }
            val l = if (h.isEmpty()) d.items else d.items.filter { it.cat !in h }
            View(h, d.cats.filter { it.id !in h }.sortedByDescending { "${k.name}:${it.id}" in pins }, l, l.map { norm(it.name) }, mine)
        }
        if (gen != generation) return
        data = d; hidden = v.hidden; keys = v.keys; cats = v.cats; items = v.items; hiddenCats = v.mine; titles = null
        if (cat in v.hidden) cat = ""
        updatedAt = d.at; loaded = true
    }

    /** Identifiants de guide de toutes les chaînes, catégories masquées comprises. */
    fun epgIds(): Set<String> = (data?.items ?: items).mapNotNullTo(HashSet()) { it.epg.ifEmpty { null } }

    private var titles: Map<String, Item>? = null
    /** Éléments du catalogue qui portent l'un de ces titres, dans l'ordre demandé. */
    suspend fun byTitles(works: List<List<String>>, max: Int): List<Item> = withContext(Dispatchers.Default) {
        val l = items
        val m = titles ?: HashMap<String, Item>(l.size * 2).also { h -> l.forEach { h.putIfAbsent(norm(cleanTitle(it.name)), it) } }.also { titles = it }
        works.asSequence().mapNotNull { w -> w.firstNotNullOfOrNull { m[norm(it)] } }.distinctBy { it.id }.take(max).toList()
    }

    /** À rappeler quand le contrôle parental ou les catégories masquées / épinglées changent. */
    suspend fun reapply() { data?.let { show(it, generation) } }

    fun clear() {
        generation++
        data = null; hiddenCats = emptyList(); titles = null; items = emptyList(); keys = emptyList(); cats = emptyList(); hidden = emptySet()
        cat = ""; query = ""; sort = Sort.DEFAULT; loaded = false; error = null; focusIndex = 0; updatedAt = 0
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private const val VERSION = 2

        private fun write(f: File, d: Data) {
            val tmp = File(f.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
                o.writeInt(VERSION); o.writeLong(d.at)
                o.writeInt(d.cats.size); d.cats.forEach { o.writeUTF(it.id); o.writeUTF(it.name) }
                o.writeInt(d.items.size)
                d.items.forEach { o.writeInt(it.id); o.writeUTF(it.name); o.writeUTF(it.icon); o.writeFloat(it.rating); o.writeUTF(it.ext); o.writeUTF(it.cat); o.writeUTF(it.epg); o.writeLong(it.added); o.writeInt(it.archive) }
            }
            tmp.renameTo(f)
        }

        private fun read(f: File): Data? {
            if (!f.exists()) return null
            return DataInputStream(f.inputStream().buffered(1 shl 16)).use { i ->
                if (i.readInt() != VERSION) return null
                val at = i.readLong()
                val cats = List(i.readInt()) { Category(i.readUTF(), i.readUTF()) }
                Data(cats, List(i.readInt()) { Item(i.readInt(), i.readUTF(), i.readUTF(), i.readFloat(), i.readUTF().intern(), i.readUTF().intern(), i.readUTF(), i.readLong(), i.readInt()) }, at)
            }
        }

        fun deleteCaches(ctx: Context, account: String) { ctx.filesDir.listFiles()?.filter { it.name.startsWith("cat_$account") || it.name.startsWith("guide_$account") }?.forEach { it.delete() } }
    }
}
