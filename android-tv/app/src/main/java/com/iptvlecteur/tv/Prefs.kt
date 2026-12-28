package com.iptvlecteur.tv

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest

/** Réglages de l'app. */
object Prefs {
    private lateinit var p: SharedPreferences
    var hideAdult by mutableStateOf(true); private set
    var hasPin by mutableStateOf(false); private set
    var liveTs by mutableStateOf(false); private set

    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        hideAdult = p.getBoolean("hideAdult", true)
        hasPin = p.getString("pin", null) != null
        liveTs = p.getBoolean("liveTs", false)
    }

    fun changeHideAdult(v: Boolean) { hideAdult = v; p.edit().putBoolean("hideAdult", v).apply() }
    fun changeLiveTs(v: Boolean) { liveTs = v; p.edit().putBoolean("liveTs", v).apply() }

    fun setPin(pin: String?) {
        p.edit().apply { if (pin == null) remove("pin") else putString("pin", sha("iptv-tv:$pin")) }.apply()
        hasPin = pin != null
    }
    fun checkPin(pin: String) = p.getString("pin", null) == sha("iptv-tv:$pin")
}

fun sha(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/** Mêmes mots-clés que l'app Tauri. */
fun isAdult(name: String): Boolean {
    val n = name.lowercase()
    return listOf("adult", "xxx", "porn", "+18", "18+", "erotic", "érotique", "sexe", "sex ", "hentai").any { it in n }
}
