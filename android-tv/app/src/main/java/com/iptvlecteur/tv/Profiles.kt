package com.iptvlecteur.tv

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/** Une personne : son abonnement, et des favoris / un historique à elle. Deux profils peuvent partager le même abonnement. */
data class Profile(val id: String, val name: String, val server: String, val user: String, val pass: String) {
    val ready get() = server.isNotEmpty() && user.isNotEmpty() && pass.isNotEmpty()
    fun api() = Xtream(server, user, pass)
}

object Profiles {
    private lateinit var p: SharedPreferences
    val list = mutableStateListOf<Profile>()
    var activeId by mutableStateOf(""); private set
    val active get() = list.firstOrNull { it.id == activeId }

    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.getSharedPreferences("profiles", Context.MODE_PRIVATE)
        runCatching {
            val a = JSONArray(p.getString("list", "[]"))
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); list += Profile(o.getString("id"), o.getString("name"), o.getString("server"), o.getString("user"), o.optString("pass")) }
        }
        activeId = p.getString("active", "")!!
        // versions précédentes : un seul compte, dans « creds », dont la bibliothèque s'appelle « library »
        val old = ctx.getSharedPreferences("creds", Context.MODE_PRIVATE)
        val s = old.getString("server", null)
        if (list.isEmpty() && s != null) {
            list += Profile("main", "Principal", s, old.getString("user", "")!!, old.getString("pass", "")!!)
            activeId = "main"
            save(sync = true)
            old.edit().clear().apply()
        }
    }

    private fun save(sync: Boolean = false) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("server", it.server).put("user", it.user).put("pass", it.pass)) }
        val e = p.edit().putString("list", a.toString()).putString("active", activeId)
        if (sync) e.commit() else e.apply()
    }

    fun newId() = if (list.none { it.id == "main" }) "main" else java.util.UUID.randomUUID().toString().take(8)

    fun put(x: Profile) {
        val i = list.indexOfFirst { it.id == x.id }
        if (i >= 0) list[i] = x else list += x
        save()
    }

    fun select(id: String) { activeId = id; save() }

    fun remove(ctx: Context, id: String) {
        list.removeAll { it.id == id }
        if (activeId == id) activeId = ""
        save()
        ctx.getSharedPreferences(Library.fileFor(id), Context.MODE_PRIVATE).edit().clear().apply()
    }
}
