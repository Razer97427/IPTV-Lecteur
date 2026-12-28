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

enum class Kind(val label: String) { VOD("Films"), SERIES("Séries"), LIVE("Chaînes") }

/** Un film, une série ou une chaîne (champs minimaux : un catalogue peut compter des dizaines de milliers d'entrées). */
data class Item(val id: Int, val name: String, val icon: String, val rating: Float, val ext: String, val cat: String)

data class Category(val id: String, val name: String)

data class Info(val plot: String, val year: String, val duration: String, val genre: String, val cast: String, val director: String, val backdrop: String)

data class Episode(val id: Int, val season: Int, val num: Int, val title: String, val ext: String, val plot: String, val duration: String)

data class SeriesInfo(val info: Info, val seasons: Map<Int, List<Episode>>)

data class Programme(val title: String, val start: Long, val stop: Long, val desc: String)

class Xtream(server: String, private val user: String, private val pass: String) {
    private val base = server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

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

    private fun catAction(k: Kind) = when (k) { Kind.VOD -> "get_vod_categories"; Kind.SERIES -> "get_series_categories"; Kind.LIVE -> "get_live_categories" }
    private fun listAction(k: Kind) = when (k) { Kind.VOD -> "get_vod_streams"; Kind.SERIES -> "get_series"; Kind.LIVE -> "get_live_streams" }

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
                var id = 0; var name = ""; var icon = ""; var rating = 0f; var ext = ""; var cat = ""
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "stream_id", "series_id" -> id = r.str().toIntOrNull() ?: 0
                    "name" -> name = r.str()
                    "stream_icon", "cover" -> if (icon.isEmpty()) icon = r.str() else r.skipValue()
                    "rating" -> rating = r.str().toFloatOrNull() ?: 0f
                    "container_extension" -> ext = r.str()
                    "category_id" -> cat = r.str()
                    else -> r.skipValue()
                }
                r.endObject()
                if (id != 0) out += Item(id, name, icon, rating, ext.ifEmpty { "mp4" }.intern(), cat.intern())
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
    )

    suspend fun vodInfo(id: Int): Info = get(url("get_vod_info", "&vod_id=$id")) { s ->
        infoOf(JSONObject(s.bufferedReader().readText()).optJSONObject("info") ?: JSONObject())
    }

    suspend fun seriesInfo(id: Int): SeriesInfo = get(url("get_series_info", "&series_id=$id")) { s ->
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
                    title = e.optString("title"),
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
            Programme(b64(e.optString("title")), e.optString("start_timestamp").toLongOrNull() ?: 0, e.optString("stop_timestamp").toLongOrNull() ?: 0, b64(e.optString("description")))
        }
    }

    private fun b64(s: String) = try { String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8) } catch (e: Exception) { s }

    fun movieUrl(m: Item) = "$base/movie/${enc(user)}/${enc(pass)}/${m.id}.${m.ext}"
    fun episodeUrl(e: Episode) = "$base/series/${enc(user)}/${enc(pass)}/${e.id}.${e.ext}"
    fun liveUrl(c: Item) = "$base/live/${enc(user)}/${enc(pass)}/${c.id}.m3u8"
}

private fun JsonReader.str(): String = when (peek()) {
    JsonToken.NULL -> { nextNull(); "" }
    JsonToken.STRING, JsonToken.NUMBER -> nextString()
    JsonToken.BOOLEAN -> nextBoolean().toString()
    else -> { skipValue(); "" }
}
