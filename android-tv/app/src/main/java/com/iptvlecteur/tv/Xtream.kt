package com.iptvlecteur.tv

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

/** Un film du catalogue (champs minimaux : un catalogue peut compter des dizaines de milliers d'entrées). */
data class Movie(val id: Int, val name: String, val icon: String, val rating: Float, val ext: String, val cat: String)

data class Category(val id: String, val name: String)

data class MovieInfo(val plot: String, val year: String, val duration: String, val genre: String, val cast: String, val director: String, val backdrop: String)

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

    /** Vérifie l'identité du compte. */
    suspend fun login(): String = get(url("")) { s ->
        val o = JSONObject(s.bufferedReader().readText())
        val ui = o.optJSONObject("user_info") ?: error("Réponse inattendue du serveur")
        if (ui.optString("auth") != "1") error("Identifiants refusés")
        ui.optString("status", "")
    }

    suspend fun categories(): List<Category> = get(url("get_vod_categories")) { s ->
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

    /** Tout le catalogue de films, lu en flux pour ne jamais garder la réponse brute en mémoire. */
    suspend fun movies(): List<Movie> = get(url("get_vod_streams")) { s ->
        val out = ArrayList<Movie>(30000)
        JsonReader(InputStreamReader(s, "UTF-8")).use { r ->
            r.beginArray()
            while (r.hasNext()) {
                var id = 0; var name = ""; var icon = ""; var rating = 0f; var ext = "mp4"; var cat = ""
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "stream_id" -> id = r.str().toIntOrNull() ?: 0
                    "name" -> name = r.str()
                    "stream_icon" -> icon = r.str()
                    "rating" -> rating = r.str().toFloatOrNull() ?: 0f
                    "container_extension" -> ext = r.str().ifEmpty { "mp4" }
                    "category_id" -> cat = r.str()
                    else -> r.skipValue()
                }
                r.endObject()
                if (id != 0) out += Movie(id, name.intern(), icon, rating, ext.intern(), cat.intern())
            }
            r.endArray()
        }
        out
    }

    suspend fun info(id: Int): MovieInfo = get(url("get_vod_info", "&vod_id=$id")) { s ->
        val o = JSONObject(s.bufferedReader().readText()).optJSONObject("info") ?: JSONObject()
        val bd = o.optJSONArray("backdrop_path")?.optString(0).orEmpty()
        MovieInfo(
            plot = o.optString("plot").ifEmpty { o.optString("description") },
            year = o.optString("releasedate").take(4),
            duration = o.optString("duration"),
            genre = o.optString("genre"),
            cast = o.optString("cast").ifEmpty { o.optString("actors") },
            director = o.optString("director"),
            backdrop = bd,
        )
    }

    fun movieUrl(m: Movie) = "$base/movie/${enc(user)}/${enc(pass)}/${m.id}.${m.ext}"
}

private fun JsonReader.str(): String = when (peek()) {
    JsonToken.NULL -> { nextNull(); "" }
    JsonToken.STRING, JsonToken.NUMBER -> nextString()
    JsonToken.BOOLEAN -> nextBoolean().toString()
    else -> { skipValue(); "" }
}
