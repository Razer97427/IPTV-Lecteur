package com.iptvlecteur.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Complète les fiches (résumé, fond, bande-annonce, titres proches) quand le fournisseur ne donne pas tout. */
object Tmdb {
    // même clé que l'app Tauri (src-tauri/src/keys.rs)
    private const val KEY = "431a8708161bcd1f1fbe7536137e61ed"
    private const val IMG = "https://image.tmdb.org/t/p/"

    data class More(val plot: String, val backdrop: String, val year: String, val genre: String, val trailer: String, /** Pour chaque œuvre proche : ses titres possibles (français, original). */ val similar: List<List<String>>)

    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
    private val cache = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, More>(16, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, More>) = size > 100
    })

    private fun get(path: String, q: String = ""): JSONObject =
        http.newCall(Request.Builder().url("https://api.themoviedb.org/3/$path?api_key=$KEY&language=fr-FR$q").build()).execute().use { r ->
            if (!r.isSuccessful) error("TMDB ${r.code}")
            JSONObject(r.body.string())
        }

    /** null si rien trouvé ou hors ligne : ces infos sont toujours facultatives. */
    suspend fun find(kind: Kind, item: Item, info: Info?): More? {
        val key = "$kind${item.id}"
        cache[key]?.let { return it }
        return try {
            withContext(Dispatchers.IO) {
                val type = if (kind == Kind.SERIES) "tv" else "movie"
                val title = cleanTitle(item.name)
                val id = info?.tmdb?.toIntOrNull()?.takeIf { it > 0 } ?: search(type, title, info?.year ?: "") ?: return@withContext null
                val o = get("$type/$id", "&append_to_response=videos,recommendations,similar&include_video_language=fr,en")
                fun <T> list(k: String, f: (JSONObject) -> T) = o.optJSONObject(k)?.optJSONArray("results")?.let { a -> (0 until a.length()).map { f(a.getJSONObject(it)) } }.orEmpty()
                val vids = o.optJSONObject("videos")?.optJSONArray("results")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty().filter { it.optString("site") == "YouTube" }
                val trailer = vids.sortedBy { (if (it.optString("type") == "Trailer") 0 else 2) + (if (it.optString("iso_639_1") == "fr") 0 else 1) }.firstOrNull()?.optString("key").orEmpty()
                val names = { x: JSONObject -> listOf("title", "original_title", "name", "original_name").mapNotNull { k -> x.optString(k).ifEmpty { null } }.distinct() }
                More(
                    plot = o.optString("overview"),
                    backdrop = o.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { IMG + "w1280" + it }.orEmpty(),
                    year = o.optString("release_date").ifEmpty { o.optString("first_air_date") }.take(4),
                    genre = o.optJSONArray("genres")?.let { a -> (0 until a.length()).joinToString(", ") { a.getJSONObject(it).optString("name") } }.orEmpty(),
                    trailer = trailer,
                    similar = (list("recommendations", names) + list("similar", names)).distinct(),
                )
            }?.also { cache[key] = it }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    private fun search(type: String, title: String, year: String): Int? {
        val a = get("search/$type", "&query=" + URLEncoder.encode(title, "UTF-8")).optJSONArray("results") ?: return null
        val l = (0 until a.length()).map { a.getJSONObject(it) }
        fun y(o: JSONObject) = o.optString("release_date").ifEmpty { o.optString("first_air_date") }.take(4)
        fun same(o: JSONObject) = listOf("title", "original_title", "name", "original_name").any { norm(o.optString(it)) == norm(title) }
        // on n'accepte qu'un titre identique : mieux vaut aucune info qu'une mauvaise
        val ok = l.filter(::same)
        return (ok.firstOrNull { year.isNotEmpty() && y(it) == year } ?: ok.firstOrNull { year.isEmpty() })?.optInt("id")
    }

    // mots très courants : suffisant pour savoir si un résumé est en français
    private val FR = Regex("\\b(le|la|les|des|une|et|est|dans|qui|pour|son|sa|ses|avec|du)\\b", RegexOption.IGNORE_CASE)
    private fun french(t: String) = FR.findAll(t).count() * 12 >= t.split(' ').size

    /** Fiche du fournisseur, complétée si le résumé ou le fond manque, ou si le résumé n'est pas en français. */
    suspend fun fill(kind: Kind, item: Item, i: Info): Info {
        if (i.plot.isNotBlank() && french(i.plot) && i.backdrop.startsWith("http")) return i
        val m = find(kind, item, i) ?: return i
        return i.copy(plot = if (i.plot.isBlank() || (m.plot.isNotBlank() && !french(i.plot))) m.plot else i.plot, backdrop = if (i.backdrop.startsWith("http")) i.backdrop else m.backdrop, year = i.year.ifEmpty { m.year }, genre = i.genre.ifEmpty { m.genre })
    }
}
