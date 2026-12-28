package com.iptvlecteur.tv

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

enum class Kind(val label: String) { HOME("Accueil"), VOD("Films"), SERIES("Séries"), LIVE("Chaînes"), GUIDE("Guide TV"), FAVS("Favoris"), SEARCH("Recherche"), DOWNLOADS("Hors-ligne"), SETTINGS("Réglages") }

/** Un film, une série ou une chaîne (champs minimaux : un catalogue peut compter des dizaines de milliers d'entrées). */
data class Item(val id: Int, val name: String, val icon: String, val rating: Float, val ext: String, val cat: String, val epg: String = "", val added: Long = 0,
    /** Jours de replay disponibles (chaînes). */ val archive: Int = 0)

data class Category(val id: String, val name: String)

data class Info(val plot: String, val year: String, val duration: String, val genre: String, val cast: String, val director: String, val backdrop: String, val tmdb: String = "", val trailer: String = "")

data class Episode(val id: Int, val season: Int, val num: Int, val title: String, val ext: String, val plot: String, val duration: String)

data class SeriesInfo(val info: Info, val seasons: Map<Int, List<Episode>>)

data class Programme(val title: String, val start: Long, val stop: Long, val desc: String,
    /** Heure de début telle que le serveur l'écrit (dans son fuseau) : c'est elle que demande le replay. */ val raw: String = "", val archive: Boolean = false)

/** Avance prise sur le début d'un replay (ms). */
const val REPLAY_LEAD = 120_000L

class Xtream(server: String, private val user: String, private val pass: String) {
    private val base = server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Identifie le compte (nom des fichiers de cache) sans révéler l'identifiant. */
    val id: String = sha("$base|$user").take(16)

    // fiches déjà consultées : l'accueil les redemande à chaque passage sur une affiche
    private val vodCache = lru<Info>(80)
    private val seriesCache = lru<SeriesInfo>(20)
    private fun <T> lru(max: Int): MutableMap<Int, T> = java.util.Collections.synchronizedMap(object : LinkedHashMap<Int, T>(16, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, T>) = size > max
    })

    data class Account(val status: String, val expires: Long, val active: Int, val max: Int)

    suspend fun account(): Account = get(url("")) { s ->
        val u = JSONObject(s.bufferedReader().readText()).optJSONObject("user_info") ?: error("Réponse inattendue du serveur")
        Account(u.optString("status"), u.optString("exp_date").toLongOrNull() ?: 0, u.optString("active_cons").toIntOrNull() ?: 0, u.optString("max_connections").toIntOrNull() ?: 0)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun url(action: String, extra: String = "") =
        "$base/player_api.php?username=${enc(user)}&password=${enc(pass)}&action=$action$extra"

    private suspend fun <T> get(url: String, parse: (java.io.InputStream) -> T): T = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("Le serveur a répondu ${r.code}")
            parse(r.body.byteStream())
        }
    }

    suspend fun login(): String = get(url("")) { s ->
        val o = JSONObject(s.bufferedReader().readText())
        val ui = o.optJSONObject("user_info") ?: error("Réponse inattendue du serveur")
        if (ui.optString("auth") != "1") error("Identifiants refusés")
        ui.optString("status", "")
    }

    private fun catAction(k: Kind) = when (k) { Kind.VOD -> "get_vod_categories"; Kind.SERIES -> "get_series_categories"; else -> "get_live_categories" }
    private fun listAction(k: Kind) = when (k) { Kind.VOD -> "get_vod_streams"; Kind.SERIES -> "get_series"; else -> "get_live_streams" }

    suspend fun categories(k: Kind): List<Category> = get(url(catAction(k))) { s ->
        val out = ArrayList<Category>()
        JsonReader(InputStreamReader(s, "UTF-8")).use { r ->
            r.beginArray()
            while (r.hasNext()) {
                var id = ""; var name = ""
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "category_id" -> id = r.str()
                    "category_name" -> name = r.str()
                    else -> r.skipValue()
                }
                r.endObject()
                out += Category(id, name)
            }
            r.endArray()
        }
        out
    }

    /** Tout le catalogue, lu en flux pour ne jamais garder la réponse brute en mémoire. */
    suspend fun items(k: Kind): List<Item> = get(url(listAction(k))) { s ->
        val out = ArrayList<Item>(30000)
        JsonReader(InputStreamReader(s, "UTF-8")).use { r ->
            r.beginArray()
            while (r.hasNext()) {
                var id = 0; var name = ""; var icon = ""; var rating = 0f; var ext = ""; var cat = ""; var epg = ""; var added = 0L; var arch = 0; var days = 0
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "stream_id", "series_id" -> id = r.str().toIntOrNull() ?: 0
                    "name" -> name = r.str()
                    "stream_icon", "cover" -> if (icon.isEmpty()) icon = r.str() else r.skipValue()
                    "rating" -> rating = r.str().toFloatOrNull() ?: 0f
                    "container_extension" -> ext = r.str()
                    "category_id" -> cat = r.str()
                    "epg_channel_id" -> epg = r.str()
                    "added", "last_modified" -> added = r.str().toLongOrNull() ?: 0L
                    "tv_archive" -> arch = r.str().toIntOrNull() ?: 0
                    "tv_archive_duration" -> days = r.str().toIntOrNull() ?: 0
                    else -> r.skipValue()
                }
                r.endObject()
                if (id != 0) out += Item(id, name, icon, rating, ext.ifEmpty { "mp4" }.intern(), cat.intern(), epg, added, if (arch == 1) days.coerceAtLeast(1) else 0)
            }
            r.endArray()
        }
        out
    }

    private fun infoOf(o: JSONObject) = Info(
        plot = o.optString("plot").ifEmpty { o.optString("description") },
        year = o.optString("releasedate").ifEmpty { o.optString("releaseDate") }.take(4),
        duration = o.optString("duration"),
        genre = o.optString("genre"),
        cast = o.optString("cast").ifEmpty { o.optString("actors") },
        director = o.optString("director"),
        backdrop = o.optJSONArray("backdrop_path")?.optString(0).orEmpty(),
        tmdb = o.optString("tmdb_id").ifEmpty { o.optString("tmdb") },
        trailer = o.optString("youtube_trailer").let { t -> Regex("[A-Za-z0-9_-]{11}").findAll(t).lastOrNull()?.value ?: "" },
    )

    suspend fun vodInfo(id: Int): Info = vodCache[id] ?: loadVod(id).also { vodCache[id] = it }
    suspend fun seriesInfo(id: Int): SeriesInfo = seriesCache[id] ?: loadSeries(id).also { seriesCache[id] = it }

    private suspend fun loadVod(id: Int): Info = get(url("get_vod_info", "&vod_id=$id")) { s ->
        infoOf(JSONObject(s.bufferedReader().readText()).optJSONObject("info") ?: JSONObject())
    }

    private suspend fun loadSeries(id: Int): SeriesInfo = get(url("get_series_info", "&series_id=$id")) { s ->
        val o = JSONObject(s.bufferedReader().readText())
        val seasons = sortedMapOf<Int, List<Episode>>()
        val eps = o.optJSONObject("episodes")
        if (eps != null) for (key in eps.keys()) {
            val arr = eps.optJSONArray(key) ?: continue
            val list = ArrayList<Episode>()
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val inf = e.optJSONObject("info")
                list += Episode(
                    id = e.optString("id").toIntOrNull() ?: continue,
                    season = key.toIntOrNull() ?: 0,
                    num = e.optInt("episode_num"),
                    // « Série - S01E02 - Titre » → « Titre »
                    title = e.optString("title").let { t -> t.replace(Regex("^.*S\\d+\\s*E\\d+\\s*[-:.]?\\s*", RegexOption.IGNORE_CASE), "").ifBlank { "Épisode ${e.optInt("episode_num")}" } },
                    ext = e.optString("container_extension", "mp4"),
                    plot = inf?.optString("plot").orEmpty(),
                    duration = inf?.optString("duration").orEmpty(),
                )
            }
            seasons[key.toIntOrNull() ?: 0] = list.sortedBy { it.num }
        }
        SeriesInfo(infoOf(o.optJSONObject("info") ?: JSONObject()), seasons)
    }

    /** Programme en cours et suivants d'une chaîne. */
    suspend fun shortEpg(streamId: Int): List<Programme> = get(url("get_short_epg", "&stream_id=$streamId&limit=3")) { s ->
        val arr = JSONObject(s.bufferedReader().readText()).optJSONArray("epg_listings") ?: return@get emptyList()
        (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            prog(e)
        }
    }

    private fun prog(e: JSONObject) = Programme(b64(e.optString("title")).trim(), e.optString("start_timestamp").toLongOrNull() ?: 0, e.optString("stop_timestamp").toLongOrNull() ?: 0,
        b64(e.optString("description")).trim(), e.optString("start"), e.optString("has_archive") == "1")

    /** Tout le programme connu d'une chaîne, émissions passées comprises. */
    suspend fun fullEpg(streamId: Int): List<Programme> = get(url("get_simple_data_table", "&stream_id=$streamId")) { s ->
        val arr = JSONObject(s.bufferedReader().readText()).optJSONArray("epg_listings") ?: return@get emptyList()
        (0 until arr.length()).map { prog(arr.getJSONObject(it)) }.filter { it.start > 0 && it.stop > it.start }.distinctBy { it.start }.sortedBy { it.start }
    }

    /**
     * Guide XMLTV du fournisseur, lu en flux : on ne garde que les programmes des chaînes demandées
     * entre « maintenant − 1 h » et « maintenant + 10 h ». onProgress : Mo lus et ce qui est déjà connu, tous les 3 Mo.
     */
    suspend fun guide(wanted: Set<String>, onProgress: (Int, Map<String, List<Programme>>) -> Unit = { _, _ -> }): Map<String, List<Programme>> =
        get("$base/xmltv.php?username=${enc(user)}&password=${enc(pass)}") { s ->
            val now = System.currentTimeMillis() / 1000
            val from = now - 3600; val to = now + 10 * 3600
            val out = HashMap<String, ArrayList<Programme>>()
            val p = android.util.Xml.newPullParser()
            // certains serveurs font précéder le XML d'un BOM UTF-8 : le parseur le refuse
            var read = 0L; var step = 0L
            val counted = object : java.io.FilterInputStream(s) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it > 0) read += it }
            }
            val bin = java.io.BufferedInputStream(counted, 8192)
            bin.mark(3)
            val head = ByteArray(3)
            val got = bin.read(head)
            if (!(got == 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte())) bin.reset()
            p.setInput(InputStreamReader(bin, "UTF-8"))
            var ev = p.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG && p.name == "programme") {
                    val ch = p.getAttributeValue(null, "channel") ?: ""
                    val st = xmltvTime(p.getAttributeValue(null, "start"))
                    val en = xmltvTime(p.getAttributeValue(null, "stop"))
                    var title = ""; var desc = ""
                    val keep = ch in wanted && en > from && st < to
                    // lit jusqu'à la fin de <programme>
                    var depth = 1
                    while (depth > 0) {
                        ev = p.next()
                        if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                            depth++
                            if (keep && p.name == "title" && title.isEmpty()) title = p.nextText().also { depth-- }
                            else if (keep && p.name == "desc" && desc.isEmpty()) desc = p.nextText().also { depth-- }
                        } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG) depth--
                    }
                    if (keep) { out.getOrPut(ch) { ArrayList() } += Programme(title, st, en, desc) }
                    if (read - step > 3_000_000) { step = read; onProgress((read / 1_000_000).toInt(), out.mapValues { (_, l) -> l.sortedBy { it.start } }) }
                }
                ev = p.next()
            }
            out.values.forEach { it.sortBy { x -> x.start } }
            out
        }

    private fun b64(s: String) = try { String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8) } catch (e: Exception) { s }

    val credPath = "/${enc(user)}/${enc(pass)}/"

    /**
     * Replay d'une émission, avec une marge avant et après (les horaires glissent souvent de quelques minutes).
     * HLS pour regarder (durée connue, avance rapide) ; ts : un seul fichier, pour télécharger.
     * Le premier morceau HLS est parfois refusé (502) : la lecture commence après, voir REPLAY_LEAD.
     */
    fun replayUrl(c: Item, p: Programme, ts: Boolean = false): String {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val from = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = utc }.parse(p.raw)!!
        val start = java.text.SimpleDateFormat("yyyy-MM-dd:HH-mm", java.util.Locale.US).apply { timeZone = utc }.format(java.util.Date(from.time - REPLAY_LEAD))
        // émission en cours : on ne demande pas ce qui n'a pas encore été diffusé
        val end = minOf(p.stop + 300, System.currentTimeMillis() / 1000 - 60)
        val min = ((end - p.start) / 60 + REPLAY_LEAD / 60_000).coerceAtLeast(3)
        return "$base/timeshift$credPath$min/$start/${c.id}.${if (ts) "ts" else "m3u8"}"
    }
    fun liveTsUrl(c: Item) = "$base/live$credPath${c.id}.ts"
    fun movieUrl(m: Item) = "$base/movie/${enc(user)}/${enc(pass)}/${m.id}.${m.ext}"
    fun episodeUrl(e: Episode) = "$base/series/${enc(user)}/${enc(pass)}/${e.id}.${e.ext}"
    fun liveUrl(c: Item) = "$base/live/${enc(user)}/${enc(pass)}/${c.id}.${if (Prefs.liveTs) "ts" else "m3u8"}"
}

private fun JsonReader.str(): String = when (peek()) {
    JsonToken.NULL -> { nextNull(); "" }
    JsonToken.STRING, JsonToken.NUMBER -> nextString()
    JsonToken.BOOLEAN -> nextBoolean().toString()
    else -> { skipValue(); "" }
}

/** « 20261228180000 +0100 » → secondes depuis 1970. */
internal fun xmltvTime(t: String?): Long {
    if (t == null || t.length < 14) return 0
    fun n(a: Int, b: Int) = t.substring(a, b).toIntOrNull() ?: 0
    val c = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))
    c.clear()
    c.set(n(0, 4), n(4, 6) - 1, n(6, 8), n(8, 10), n(10, 12), n(12, 14))
    var off = 0L
    val z = t.substring(14).trim()
    if (z.length >= 5 && (z[0] == '+' || z[0] == '-')) {
        off = ((z.substring(1, 3).toIntOrNull() ?: 0) * 3600 + (z.substring(3, 5).toIntOrNull() ?: 0) * 60).toLong()
        if (z[0] == '-') off = -off
    }
    return c.timeInMillis / 1000 - off
}
