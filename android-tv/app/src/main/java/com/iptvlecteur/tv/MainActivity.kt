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
    data object Home : Route
    data class Detail(val movie: Movie) : Route
    data class Play(val movie: Movie) : Route
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("creds", Context.MODE_PRIVATE)
        // pour les essais : adb shell am start ... --es server .. --es user .. --es pass ..
        intent?.let { i ->
            val s = i.getStringExtra("server"); val u = i.getStringExtra("user"); val p = i.getStringExtra("pass")
            if (s != null && u != null && p != null) prefs.edit().putString("server", s).putString("user", u).putString("pass", p).apply()
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF8B6CFF), background = Color(0xFF07080D), surface = Color(0xFF141826))) {
                Box(Modifier.fillMaxSize().background(Color(0xFF07080D))) { App(prefs) }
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
    var route by remember { mutableStateOf<Route>(if (api == null) Route.Login else Route.Home) }
    // l'état du catalogue survit aux allers-retours entre grille et fiche
    val catalog = remember { Catalog() }

    when (val r = route) {
        Route.Login -> LoginScreen(prefs) { api = saved(); route = Route.Home }
        Route.Home -> HomeScreen(api!!, catalog, onOpen = { route = Route.Detail(it) }, onLogout = {
            prefs.edit().clear().apply(); catalog.clear(); api = null; route = Route.Login
        })
        is Route.Detail -> {
            BackHandler { route = Route.Home }
            DetailScreen(api!!, r.movie, onPlay = { route = Route.Play(r.movie) })
        }
        is Route.Play -> {
            BackHandler { route = Route.Detail(r.movie) }
            PlayerScreen(api!!.movieUrl(r.movie), r.movie.name)
        }
    }
}
