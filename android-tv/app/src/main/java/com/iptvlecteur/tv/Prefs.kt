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

    /** Langue audio préférée : "" (celle du flux), "fr", "en". */
    var audio by mutableStateOf("fr"); private set
    /** Sous-titres : "" (désactivés), "fr", "en". */
    var sub by mutableStateOf(""); private set
    var subSize by mutableStateOf(100); private set
    /** 0 adapter, 1 zoomer, 2 étirer. */
    var resize by mutableStateOf(0); private set
    /** Secondes d'avance : 15, 50 ou 120. */
    var buffer by mutableStateOf(50); private set
    /** Âge maximal du guide TV, en heures ; 0 : seulement à la demande. */
    var guideHours by mutableStateOf(24); private set
    /** Adresse XMLTV de l'utilisateur, en plus du guide du fournisseur ; vide : aucune. */
    var guideUrl by mutableStateOf(""); private set
    /** Vrai : son guide passe avant celui du fournisseur. Faux : il comble seulement les trous. */
    var guideHomeFirst by mutableStateOf(false); private set
    /** Reprises sur l'écran d'accueil d'Android TV. */
    var watchNext by mutableStateOf(true); private set

    fun changeAudio(v: String) { audio = v; p.edit().putString("audio", v).apply() }
    fun changeSub(v: String) { sub = v; p.edit().putString("sub", v).apply() }
    fun changeSubSize(v: Int) { subSize = v; p.edit().putInt("subSize", v).apply() }
    fun changeResize(v: Int) { resize = v; p.edit().putInt("resize", v).apply() }
    fun changeBuffer(v: Int) { buffer = v; p.edit().putInt("buffer", v).apply() }
    fun changeGuideHours(v: Int) { guideHours = v; p.edit().putInt("guideHours", v).apply() }
    fun changeGuide(url: String, first: Boolean) { guideUrl = url.trim(); guideHomeFirst = first; p.edit().putString("guideUrl", guideUrl).putBoolean("guideHomeFirst", first).apply() }
    fun changeWatchNext(v: Boolean) { watchNext = v; p.edit().putBoolean("watchNext", v).apply() }

    /** Réglages à sauvegarder (jamais le code PIN). */
    fun export(): org.json.JSONObject = org.json.JSONObject().put("hideAdult", hideAdult).put("liveTs", liveTs).put("audio", audio).put("sub", sub).put("subSize", subSize).put("resize", resize).put("buffer", buffer).put("watchNext", watchNext).put("guideHours", guideHours).put("guideHomeFirst", guideHomeFirst)
        // une adresse avec « ? » ou « @ » peut contenir un mot de passe : elle ne va pas dans la sauvegarde
        .put("guideUrl", if ('?' in guideUrl || '@' in guideUrl) "" else guideUrl)
    fun import(o: org.json.JSONObject) {
        // une sauvegarde ne doit pas permettre de contourner le code PIN
        if (!hasPin) changeHideAdult(o.optBoolean("hideAdult", hideAdult))
        changeLiveTs(o.optBoolean("liveTs", liveTs)); changeAudio(o.optString("audio", audio)); changeSub(o.optString("sub", sub))
        changeSubSize(o.optInt("subSize", subSize)); changeResize(o.optInt("resize", resize).coerceIn(0, 2)); changeBuffer(o.optInt("buffer", buffer).coerceIn(15, 120)); changeWatchNext(o.optBoolean("watchNext", watchNext)); changeGuideHours(o.optInt("guideHours", guideHours).coerceIn(0, 24))
        if (guideUrl.isEmpty()) changeGuide(o.optString("guideUrl"), o.optBoolean("guideHomeFirst"))
    }

    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        hideAdult = p.getBoolean("hideAdult", true)
        hasPin = p.getString("pin", null) != null
        liveTs = p.getBoolean("liveTs", false)
        audio = p.getString("audio", "fr")!!; sub = p.getString("sub", "")!!; subSize = p.getInt("subSize", 100)
        resize = p.getInt("resize", 0); buffer = p.getInt("buffer", 50); watchNext = p.getBoolean("watchNext", true); guideHours = p.getInt("guideHours", 24)
        guideUrl = p.getString("guideUrl", "")!!; guideHomeFirst = p.getBoolean("guideHomeFirst", false)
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
