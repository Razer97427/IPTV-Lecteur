package com.iptvlecteur.tv

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject

data class Fav(val kind: Kind, val item: Item)

/** Une lecture commencée : de quoi la reprendre là où on s'est arrêté. */
data class Hist(val kind: Kind, val item: Item, val title: String, val url: String, val pos: Long, val dur: Long, val at: Long)

/** Favoris et historique de lecture (position de reprise), conservés sur l'appareil. */
object Library {
    private lateinit var p: SharedPreferences
    val favs = mutableStateListOf<Fav>()
    val history = mutableStateListOf<Hist>()

    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.getSharedPreferences("library", Context.MODE_PRIVATE)
        runCatching {
            val a = JSONArray(p.getString("favs", "[]"))
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); favs += Fav(Kind.valueOf(o.getString("kind")), item(o.getJSONObject("item"))) }
        }
        runCatching {
            val a = JSONArray(p.getString("hist", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                history += Hist(Kind.valueOf(o.getString("kind")), item(o.getJSONObject("item")), o.getString("title"), o.getString("url"), o.getLong("pos"), o.getLong("dur"), o.getLong("at"))
            }
        }
    }

    private fun json(i: Item) = JSONObject().put("id", i.id).put("name", i.name).put("icon", i.icon).put("rating", i.rating.toDouble()).put("ext", i.ext).put("cat", i.cat).put("epg", i.epg)
    private fun item(o: JSONObject) = Item(o.getInt("id"), o.getString("name"), o.optString("icon"), o.optDouble("rating").toFloat(), o.optString("ext", "mp4"), o.optString("cat"), o.optString("epg"))

    private fun save() {
        p.edit()
            .putString("favs", JSONArray().also { a -> favs.forEach { a.put(JSONObject().put("kind", it.kind.name).put("item", json(it.item))) } }.toString())
            .putString("hist", JSONArray().also { a -> history.forEach { a.put(JSONObject().put("kind", it.kind.name).put("item", json(it.item)).put("title", it.title).put("url", it.url).put("pos", it.pos).put("dur", it.dur).put("at", it.at)) } }.toString())
            .apply()
    }

    fun isFav(k: Kind, i: Item) = favs.any { it.kind == k && it.item.id == i.id }
    fun toggleFav(k: Kind, i: Item) {
        val idx = favs.indexOfFirst { it.kind == k && it.item.id == i.id }
        if (idx >= 0) favs.removeAt(idx) else favs.add(0, Fav(k, i))
        save()
    }

    fun posFor(url: String): Long = history.firstOrNull { it.url == url }?.pos ?: 0

    /** Enregistre la position ; une lecture terminée (≥ 95 %) sort de « Reprendre ». */
    fun record(k: Kind, i: Item, title: String, url: String, pos: Long, dur: Long) {
        history.removeAll { it.url == url }
        if (pos > 10_000 && (dur <= 0 || pos < dur * 95 / 100)) history.add(0, Hist(k, i, title, url, pos, dur, System.currentTimeMillis()))
        while (history.size > 40) history.removeAt(history.size - 1)
        save()
    }

    fun clearHistory() { history.clear(); save() }
}
