package com.iptvlecteur.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sauvegarde des profils, favoris, historique et réglages dans un fichier JSON.
 * Les mots de passe n'y sont jamais : ils sont redemandés après une restauration sur un appareil neuf.
 */
object Backup {
    const val FILE = "iptv-lecteur-sauvegarde.json"

    fun export(ctx: Context): String {
        val o = JSONObject().put("app", "iptv-lecteur-tv").put("version", 1).put("date", System.currentTimeMillis()).put("settings", Prefs.export())
        val st = StoreCfg.load(ctx)
        o.put("storage", JSONObject().put("store", st.store).put("host", st.host).put("share", st.share).put("dir", st.dir).put("user", st.user))
        o.put("profiles", JSONArray().also { a ->
            Profiles.list.forEach { x ->
                val p = ctx.getSharedPreferences(Library.fileFor(x.id), Context.MODE_PRIVATE)
                val lib = JSONObject()
                Library.KEYS.forEach { k -> p.getString(k, null)?.let { lib.put(k, JSONArray(it)) } }
                // un profil jamais ouvert depuis la 0.4 peut encore contenir des adresses complètes
                val clean = if (x.ready) JSONObject(lib.toString().replace(x.api().credPath.replace("/", "\\/"), "\\/{compte}\\/")) else lib
                a.put(JSONObject().put("id", x.id).put("name", x.name).put("server", x.server).put("user", x.user).put("library", clean))
            }
        })
        return o.toString()
    }

    /** Ajoute le contenu de la sauvegarde à ce qui existe déjà : rien n'est effacé. Renvoie un message. */
    fun import(ctx: Context, text: String): String {
        val o = try { JSONObject(text) } catch (e: Exception) { error("Ce fichier n'est pas une sauvegarde") }
        if (o.optString("app") != "iptv-lecteur-tv") error("Ce fichier n'est pas une sauvegarde de l'app")
        var need = 0; var count = 0
        val a = o.optJSONArray("profiles") ?: JSONArray()
        for (i in 0 until a.length()) {
            val x = a.getJSONObject(i)
            val server = x.optString("server"); val user = x.optString("user"); val name = x.optString("name")
            // même personne = même compte et même nom ; à défaut, même compte seul
            val same = Profiles.list.filter { it.server == server && it.user == user }
            val target = same.firstOrNull { it.name == name } ?: same.singleOrNull().takeIf { a.length() == 1 } ?: run {
                val pass = same.firstOrNull()?.pass.orEmpty()
                if (pass.isEmpty()) need++
                Profile(Profiles.newId(), name, server, user, pass).also { Profiles.put(it) }
            }
            val lib = x.optJSONObject("library") ?: continue
            val p = ctx.getSharedPreferences(Library.fileFor(target.id), Context.MODE_PRIVATE)
            val e = p.edit()
            Library.KEYS.forEach { k -> lib.optJSONArray(k)?.let { n -> e.putString(k, merge(k, JSONArray(p.getString(k, "[]")), n).toString()) } }
            e.commit()
            count++
        }
        o.optJSONObject("settings")?.let { Prefs.import(it) }
        o.optJSONObject("storage")?.let { s ->
            val cur = StoreCfg.load(ctx)
            if (cur.host.isEmpty() && s.optString("host").isNotEmpty()) StoreCfg(s.optString("store", "local"), s.optString("host"), s.optString("share"), s.optString("dir"), s.optString("user")).save(StoreCfg.prefs(ctx)).also { StoreCfg.rev.intValue++ }
        }
        Profiles.active?.let { Library.open(ctx, it) }
        return "$count profil(s) restauré(s)." + if (need > 0) " Il faudra ressaisir le mot de passe de l'abonnement." else ""
    }

    private fun merge(k: String, mine: JSONArray, other: JSONArray): JSONArray {
        fun id(x: Any): String = if (x !is JSONObject) x.toString() else when (k) { "live" -> "${x.optInt("id")}"; "hist" -> x.optString("url"); else -> x.optString("kind") + x.optJSONObject("item")?.optInt("id") }
        val seen = HashSet<String>(); val out = JSONArray()
        for (src in listOf(mine, other)) for (i in 0 until src.length()) { val x = src.get(i); if (seen.add(id(x))) out.put(x) }
        return out
    }
}
