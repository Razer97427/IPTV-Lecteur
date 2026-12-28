package com.iptvlecteur.tv

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import org.json.JSONArray
import org.json.JSONObject

data class Fav(val kind: Kind, val item: Item)

/** Une lecture commencée : de quoi la reprendre là où on s'est arrêté. */
data class Hist(val kind: Kind, val item: Item, val title: String, val url: String, val pos: Long, val dur: Long, val at: Long)

/** Favoris, liste « plus tard », catégories et historique du profil actif. */
object Library {
    private var p: SharedPreferences? = null
    /** Partie « /identifiant/motdepasse/ » des adresses : jamais écrite sur le disque ni dans une sauvegarde. */
    private var cred: String? = null
    private const val HOLE = "/{compte}/"

    val favs = mutableStateListOf<Fav>()
    val later = mutableStateListOf<Fav>()
    val history = mutableStateListOf<Hist>()
    /** Dernières chaînes regardées. */
    val recentLive = mutableStateListOf<Item>()
    /** Catégories épinglées / masquées, sous la forme « VOD:12 ». */
    val pins = mutableStateMapOf<String, Boolean>()
    val hiddenCats = mutableStateMapOf<String, Boolean>()
    /** Films et épisodes vus jusqu'au bout (empreinte de l'adresse, pas l'adresse elle-même). */
    private val watched = LinkedHashSet<String>()

    val KEYS = listOf("favs", "later", "live", "hist", "watched", "pins", "hidden")

    fun fileFor(profile: String) = if (profile == "main") "library" else "library_$profile"

    fun open(ctx: Context, profile: Profile) {
        val q = ctx.applicationContext.getSharedPreferences(fileFor(profile.id), Context.MODE_PRIVATE)
        p = q
        cred = if (profile.ready) profile.api().credPath else null
        fun arr(k: String) = runCatching { JSONArray(q.getString(k, "[]")) }.getOrDefault(JSONArray())
        fun strings(k: String) = arr(k).let { a -> (0 until a.length()).map { a.getString(it) } }
        fun favList(k: String) = arr(k).let { a -> (0 until a.length()).mapNotNull { i -> runCatching { val o = a.getJSONObject(i); Fav(Kind.valueOf(o.getString("kind")), item(o.getJSONObject("item"))) }.getOrNull() } }
        favs.clear(); favs += favList("favs")
        later.clear(); later += favList("later")
        recentLive.clear(); recentLive += arr("live").let { a -> (0 until a.length()).mapNotNull { i -> runCatching { item(a.getJSONObject(i)) }.getOrNull() } }
        watched.clear(); watched += strings("watched")
        pins.clear(); strings("pins").forEach { pins[it] = true }
        hiddenCats.clear(); strings("hidden").forEach { hiddenCats[it] = true }
        history.clear()
        history += arr("hist").let { a -> (0 until a.length()).mapNotNull { i -> runCatching {
            val o = a.getJSONObject(i)
            Hist(Kind.valueOf(o.getString("kind")), item(o.getJSONObject("item")), o.getString("title"), o.getString("url").let { u -> cred?.let { u.replace(HOLE, it) } ?: u }, o.getLong("pos"), o.getLong("dur"), o.getLong("at"))
        }.getOrNull() } }
        if (cred != null) save() // réécrit les anciennes adresses sans les identifiants
    }

    fun mark(url: String) = sha(url).take(16)
    fun isWatched(url: String) = mark(url) in watched

    fun touchLive(i: Item) {
        recentLive.removeAll { it.id == i.id }
        recentLive.add(0, i)
        while (recentLive.size > 20) recentLive.removeAt(recentLive.size - 1)
        save()
    }

    /** Retire une lecture de « Reprendre » (pour une série : tous ses épisodes en cours). */
    fun removeHist(h: Hist) { history.removeAll { it.kind == h.kind && it.item.id == h.item.id }; save() }

    fun json(i: Item): JSONObject = JSONObject().put("id", i.id).put("name", i.name).put("icon", i.icon).put("rating", i.rating.toDouble()).put("ext", i.ext).put("cat", i.cat).put("epg", i.epg).put("archive", i.archive)
    fun item(o: JSONObject) = Item(o.getInt("id"), o.getString("name"), o.optString("icon"), o.optDouble("rating", 0.0).toFloat(), o.optString("ext", "mp4"), o.optString("cat"), o.optString("epg"), archive = o.optInt("archive"))

    private fun save() {
        fun favJson(l: List<Fav>) = JSONArray().also { a -> l.forEach { a.put(JSONObject().put("kind", it.kind.name).put("item", json(it.item))) } }.toString()
        val c = cred
        p?.edit()
            ?.putString("live", JSONArray().also { a -> recentLive.forEach { a.put(json(it)) } }.toString())
            ?.putString("watched", JSONArray(watched.toList()).toString())
            ?.putString("pins", JSONArray(pins.keys.toList()).toString())
            ?.putString("hidden", JSONArray(hiddenCats.keys.toList()).toString())
            ?.putString("favs", favJson(favs))
            ?.putString("later", favJson(later))
            ?.putString("hist", JSONArray().also { a -> history.forEach { a.put(JSONObject().put("kind", it.kind.name).put("item", json(it.item)).put("title", it.title).put("url", if (c != null) it.url.replace(c, HOLE) else it.url).put("pos", it.pos).put("dur", it.dur).put("at", it.at)) } }.toString())
            ?.apply()
    }

    private fun toggle(l: MutableList<Fav>, k: Kind, i: Item) {
        val idx = l.indexOfFirst { it.kind == k && it.item.id == i.id }
        if (idx >= 0) l.removeAt(idx) else l.add(0, Fav(k, i))
        save()
    }

    fun isFav(k: Kind, i: Item) = favs.any { it.kind == k && it.item.id == i.id }
    fun toggleFav(k: Kind, i: Item) = toggle(favs, k, i)
    fun isLater(k: Kind, i: Item) = later.any { it.kind == k && it.item.id == i.id }
    fun toggleLater(k: Kind, i: Item) = toggle(later, k, i)

    fun isPinned(k: Kind, cat: String) = "${k.name}:$cat" in pins
    fun togglePin(k: Kind, cat: String) { val x = "${k.name}:$cat"; if (pins.remove(x) == null) pins[x] = true; save() }
    fun isCatHidden(k: Kind, cat: String) = "${k.name}:$cat" in hiddenCats
    fun toggleHidden(k: Kind, cat: String) { val x = "${k.name}:$cat"; if (hiddenCats.remove(x) == null) { hiddenCats[x] = true; pins.remove(x) }; save() }

    fun posFor(url: String): Long = history.firstOrNull { it.url == url }?.pos ?: 0

    /** Enregistre la position ; une lecture terminée (≥ 95 %) sort de « Reprendre ». */
    fun record(k: Kind, i: Item, title: String, url: String, pos: Long, dur: Long) {
        // lecture qui n'a pas démarré (erreur réseau…) : on ne touche pas à la position déjà connue
        if (dur <= 0 && pos <= 10_000) return
        history.removeAll { it.url == url }
        if (dur > 0 && pos >= dur * 95 / 100) {
            watched += mark(url); while (watched.size > 3000) watched.remove(watched.first())
            if (k == Kind.VOD) later.removeAll { it.kind == k && it.item.id == i.id }
        }
        if (pos > 10_000 && (dur <= 0 || pos < dur * 95 / 100)) history.add(0, Hist(k, i, title, url, pos, dur, System.currentTimeMillis()))
        while (history.size > 40) history.removeAt(history.size - 1)
        save()
    }

    fun clearHistory() { history.clear(); recentLive.clear(); watched.clear(); save() }
}
