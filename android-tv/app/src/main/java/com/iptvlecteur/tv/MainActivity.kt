package com.iptvlecteur.tv

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

sealed interface Route {
    data object Login : Route
    data object Main : Route
    data class Detail(val kind: Kind, val item: Item) : Route
    /** Lecture : un film, un épisode ou une chaîne (liste + position pour le zapping). */
    data class Play(val back: Route, val title: String, val url: String, val zap: List<Item>? = null, val zapIndex: Int = 0, val kind: Kind? = null, val item: Item? = null) : Route
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(applicationContext)
        Library.init(applicationContext)
        val prefs = getSharedPreferences("creds", Context.MODE_PRIVATE)
        // pour les essais : adb shell am start ... --es server .. --es user .. --es pass ..
        intent?.let { i ->
            val s = i.getStringExtra("server"); val u = i.getStringExtra("user"); val p = i.getStringExtra("pass")
            if (s != null && u != null && p != null) prefs.edit().putString("server", s).putString("user", u).putString("pass", p).apply()
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF8B6CFF), background = Color(0xFF07080D), surface = Color(0xFF141826))) {
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF0B0D1C), Color(0xFF07080D), Color(0xFF10102A))))) { App(prefs) }
            }
        }
    }
}

@Composable
fun App(prefs: android.content.SharedPreferences) {
    fun saved(): Xtream? {
        val s = prefs.getString("server", null) ?: return null
        return Xtream(s, prefs.getString("user", "")!!, prefs.getString("pass", "")!!)
    }
    var api by remember { mutableStateOf(saved()) }
    var route by remember { mutableStateOf<Route>(if (api == null) Route.Login else Route.Main) }
    var tab by remember { mutableStateOf(Kind.HOME) }
    // les catalogues survivent aux allers-retours entre grille, fiche et lecteur
    // une seule vérification au lancement : un point apparaît sur « Réglages » si une version plus récente existe
    var updateFound by remember { mutableStateOf(false) }
    val appCtx = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) { updateFound = runCatching { Updater.check(appCtx) != null }.getOrDefault(false) }
    val catalogs = remember { Kind.entries.associateWith { Catalog() } }

    when (val r = route) {
        Route.Login -> LoginScreen(prefs) { api = saved(); route = Route.Main }
        Route.Main -> MainScreen(updateFound, api!!, tab, { tab = it }, catalogs,
            onPlayLive = { item ->
                val list = catalogs.getValue(Kind.LIVE).visible().ifEmpty { catalogs.getValue(Kind.LIVE).items }
                route = Route.Play(Route.Main, item.name, api!!.liveUrl(item), list, list.indexOfFirst { it.id == item.id }.coerceAtLeast(0))
            },
            onResume = { h -> route = Route.Play(Route.Main, h.title, h.url, kind = h.kind, item = h.item) },
            onPlayFile = { title, url -> route = Route.Play(Route.Main, title, url) },
            onOpen = { kind, item ->
                if (kind == Kind.LIVE) {
                    val list = catalogs.getValue(Kind.LIVE).visible()
                    route = Route.Play(Route.Main, item.name, api!!.liveUrl(item), list, list.indexOfFirst { it.id == item.id }.coerceAtLeast(0))
                } else route = Route.Detail(kind, item)
            },
            onLogout = { prefs.edit().clear().apply(); catalogs.values.forEach { it.clear() }; api = null; route = Route.Login })
        is Route.Detail -> {
            BackHandler { route = Route.Main }
            if (r.kind == Kind.VOD) MovieDetail(api!!, r.item, onPlay = { route = Route.Play(r, r.item.name, api!!.movieUrl(r.item), kind = Kind.VOD, item = r.item) }, onDownload = { Downloads.start(r.item.name, api!!.movieUrl(r.item), r.item.icon, r.item.ext) })
            else SeriesDetail(api!!, r.item, onPlay = { ep -> route = Route.Play(r, "${r.item.name} · S${ep.season}E${ep.num}", api!!.episodeUrl(ep), kind = Kind.SERIES, item = r.item) }, onDownload = { ep -> Downloads.start("${r.item.name} S${ep.season}E${ep.num}", api!!.episodeUrl(ep), r.item.icon, ep.ext) })
        }
        is Route.Play -> {
            BackHandler { route = r.back }
            PlayerScreen(r.url, r.title, r.zap, r.zapIndex, r.kind, r.item, liveUrl = { api!!.liveUrl(it) })
        }
    }
}
