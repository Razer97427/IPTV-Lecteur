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
import kotlinx.coroutines.launch

sealed interface Route {
    data class Login(val edit: Profile? = null) : Route
    data object Main : Route
    data class Detail(val kind: Kind, val item: Item, val back: Route = Main) : Route
    data object Profiles : Route
    data class Programme(val ch: Item, val back: Route) : Route
    /** Lecture : un film, un épisode ou une chaîne (liste + position pour le zapping). */
    data class Play(val back: Route, val title: String, val url: String, val zap: List<Item>? = null, val zapIndex: Int = 0, val kind: Kind? = null, val item: Item? = null, val fromStart: Boolean = false, val startAt: Long = 0) : Route
}

/** Reprise demandée depuis l'écran d'accueil d'Android TV. */
private var pendingResume by mutableStateOf<Pair<String, String>?>(null)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(applicationContext)
        Profiles.init(applicationContext)
        Downloads.init(applicationContext)
        Plans.init(applicationContext)
        Plans.rearm(applicationContext)
        // pour les essais : adb shell am start ... --es server .. --es user .. --es pass ..
        intent?.let { i ->
            val s = i.getStringExtra("server"); val u = i.getStringExtra("user"); val p = i.getStringExtra("pass")
            if (s != null && u != null && p != null && Profiles.list.none { it.server == s && it.user == u && it.pass == p }) {
                val x = Profile(Profiles.newId(), "Principal", s, u, p)
                Profiles.put(x); Profiles.select(x.id)
            }
        }
        if (savedInstanceState == null) readIntent(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF8B6CFF), background = Color(0xFF07080D), surface = Color(0xFF141826))) {
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF0B0D1C), Color(0xFF07080D), Color(0xFF10102A))))) { App() }
            }
        }
    }
    private fun readIntent(i: android.content.Intent?) { i?.getStringExtra("resume")?.let { pendingResume = it to i.getStringExtra("profile").orEmpty() } }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); setIntent(intent); readIntent(intent) }
    /** Dans une grille, Compose garde le premier « Retour » pour lui (il retire juste la sélection) : on le traite nous-mêmes. Le lecteur gère le sien. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val inPlayer = generateSequence<Any>(currentFocus) { (it as? android.view.View)?.parent }.any { it is androidx.media3.ui.PlayerView }
        if (event.keyCode != android.view.KeyEvent.KEYCODE_BACK || inPlayer) return super.dispatchKeyEvent(event)
        if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) onBackPressedDispatcher.onBackPressed()
        return true
    }
    override fun onStart() { super.onStart(); Plans.foreground = true }
    override fun onStop() { Plans.foreground = false; super.onStop() }
}

@Composable
fun App() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // un seul profil : on entre directement ; plusieurs : on demande qui regarde (sauf reprise depuis l'accueil de la télé)
    val start = remember {
        val want = pendingResume?.second?.let { id -> Profiles.list.firstOrNull { it.id == id } }
        (want ?: Profiles.list.singleOrNull())?.takeIf { it.ready }?.also { Profiles.select(it.id); Library.open(ctx, it) }
    }
    var api by remember { mutableStateOf(start?.api()) }
    var route by remember { mutableStateOf<Route>(if (start != null) Route.Main else if (Profiles.list.isEmpty()) Route.Login() else Route.Profiles) }
    var tab by remember { mutableStateOf(Kind.HOME) }
    // une seule vérification au lancement : un point apparaît sur « Réglages » si une version plus récente existe
    var updateFound by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) { updateFound = runCatching { Updater.check(ctx) != null }.getOrDefault(false) }
    // les catalogues et l'état de l'accueil survivent aux allers-retours entre grille, fiche et lecteur
    val catalogs = remember { Kind.entries.associateWith { Catalog() } }
    val home = remember { HomeState() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    fun enter(p: Profile) {
        val a = p.api()
        val sameAccount = api?.id == a.id
        Profiles.select(p.id); Library.open(ctx, p); home.clear()
        if (sameAccount) scope.launch { catalogs.values.forEach { it.cat = ""; it.query = ""; it.focusIndex = 0; it.reapply() } } else catalogs.values.forEach { it.clear() }
        api = a; tab = Kind.HOME; route = Route.Main
    }

    fun movie(back: Route, m: Item, fromStart: Boolean = false) = Route.Play(back, m.name, api!!.movieUrl(m), kind = Kind.VOD, item = m, fromStart = fromStart)
    fun episode(back: Route, s: Item, e: Episode) = Route.Play(back, "${s.name} · S${e.season}E${e.num}", api!!.episodeUrl(e), kind = Kind.SERIES, item = s)
    fun live(item: Item, back: Route = Route.Main): Route {
        // zapping dans la liste affichée si la chaîne en fait partie (elle peut venir des favoris ou de l'accueil)
        val cat = catalogs.getValue(Kind.LIVE)
        val list = cat.visible().takeIf { l -> l.any { it.id == item.id } } ?: cat.items.takeIf { l -> l.any { it.id == item.id } } ?: listOf(item)
        return Route.Play(back, item.name, api!!.liveUrl(item), list, list.indexOfFirst { it.id == item.id }.coerceAtLeast(0))
    }
    /** Fin d'un épisode : on enchaîne sur le suivant ; sinon on revient à l'écran précédent. */
    fun next(r: Route.Play, orBack: Boolean) {
        val s = r.item
        if (orBack && SleepTimer.atEnd) { SleepTimer.atEnd = false; route = r.back; return }
        if (r.kind != Kind.SERIES || s == null) { if (orBack) route = r.back; return }
        scope.launch {
            val a = api ?: return@launch
            val flat = runCatching { a.seriesInfo(s.id).seasons.values.flatten() }.getOrDefault(emptyList())
            val i = flat.indexOfFirst { a.episodeUrl(it) == r.url }
            val n = if (i >= 0) flat.getOrNull(i + 1) else null
            if (route !== r) return@launch // l'utilisateur est parti entre-temps
            if (n != null) route = episode(r.back, s, n) else if (orBack) route = r.back
        }
    }

    fun open(kind: Kind, item: Item, back: Route = Route.Main) { route = if (kind == Kind.LIVE) live(item, back) else Route.Detail(kind, item, back) }

    // minuterie : à l'heure dite, la lecture s'arrête et la télé peut se mettre en veille
    androidx.compose.runtime.LaunchedEffect(SleepTimer.at) {
        val at = SleepTimer.at
        if (at > 0) { kotlinx.coroutines.delay((at - System.currentTimeMillis()).coerceAtLeast(0)); SleepTimer.at = 0; (route as? Route.Play)?.let { route = it.back } }
    }
    // reprises proposées sur l'écran d'accueil d'Android TV ; on attend les catalogues pour ne pas y montrer une catégorie masquée
    val ready = catalogs.getValue(Kind.VOD).loaded && catalogs.getValue(Kind.SERIES).loaded
    val shownHist = if (!ready || !Prefs.watchNext) emptyList() else Library.history.filter { catalogs[it.kind]?.isHidden(it.item) != true }.distinctBy { it.kind to it.item.id }
    androidx.compose.runtime.LaunchedEffect(ready, Prefs.watchNext, shownHist.map { it.url to it.pos / 60_000 }) { if (ready || !Prefs.watchNext) { kotlinx.coroutines.delay(2000); WatchNext.sync(ctx.applicationContext, shownHist) } }
    androidx.compose.runtime.LaunchedEffect(pendingResume) {
        val (mark, prof) = pendingResume ?: return@LaunchedEffect
        pendingResume = null
        if (prof != Profiles.activeId || api == null) Profiles.list.firstOrNull { it.id == prof && it.ready }?.let { enter(it) } ?: return@LaunchedEffect
        Library.history.firstOrNull { Library.mark(it.url) == mark }?.let { h -> route = Route.Play(Route.Main, h.title, h.url, kind = h.kind, item = h.item) }
    }

    when (val r = route) {
        is Route.Login -> {
            if (Profiles.list.isNotEmpty()) BackHandler { route = Route.Profiles }
            LoginScreen(r.edit) { enter(it) }
        }
        Route.Profiles -> {
            if (api != null && Profiles.active != null) BackHandler { route = Route.Main }
            ProfilesScreen(onPick = { enter(it) }, onLogin = { route = Route.Login(it) })
        }
        Route.Main -> { if (tab != Kind.HOME) BackHandler { tab = Kind.HOME }; MainScreen(updateFound, home, { route = movie(Route.Main, it) }, api!!, tab, { tab = it }, catalogs,
            onPlayLive = { route = live(it) },
            onResume = { h -> route = Route.Play(Route.Main, h.title, h.url, kind = h.kind, item = h.item) },
            onPlayFile = { title, url -> route = Route.Play(Route.Main, title, url) },
            onOpen = { kind, item -> open(kind, item) },
            onProfiles = { route = Route.Profiles }) }
        is Route.Detail -> {
            BackHandler { route = r.back }
            androidx.compose.runtime.key(r) {
                if (r.kind == Kind.VOD) MovieDetail(api!!, catalogs.getValue(Kind.VOD), r.item, onOpen = { open(Kind.VOD, it, r) }, onPlay = { route = movie(r, r.item, it) }, onDownload = { Downloads.start(r.item.name, api!!.movieUrl(r.item), r.item.icon, r.item.ext) })
                else SeriesDetail(api!!, catalogs.getValue(Kind.SERIES), r.item, onOpen = { open(Kind.SERIES, it, r) }, onPlay = { ep -> route = episode(r, r.item, ep) }, onDownload = { ep -> Downloads.start("${r.item.name} S${ep.season}E${ep.num}", api!!.episodeUrl(ep), r.item.icon, ep.ext) })
            }
        }
        is Route.Programme -> {
            BackHandler { route = r.back }
            ProgrammeScreen(api!!, r.ch, onLive = { route = live(r.ch, r) }, onReplay = { p -> route = Route.Play(r, "${p.title} · ${cleanTitle(r.ch.name)}", api!!.replayUrl(r.ch, p), startAt = REPLAY_LEAD) })
        }
        is Route.Play -> {
            BackHandler { route = r.back }
            androidx.compose.runtime.key(r) {
                PlayerScreen(api!!, r.url, r.title, r.zap, r.zapIndex, r.kind, r.item, r.fromStart, r.startAt, onEnded = { next(r, true) }, onNext = { next(r, false) })
            }
        }
    }
    ItemMenuHost(onOpen = { k, i -> open(k, i, route.takeIf { it is Route.Detail } ?: Route.Main) }, onProgramme = { route = Route.Programme(it, Route.Main) })
    Plans.due?.let { d ->
        MenuBox("${d.title} commence", "Dans une minute sur ${d.ch.name}", listOf(Act("▶  Regarder") { if (api != null && d.profile == Profiles.activeId) route = live(d.ch) }, Act("Ignorer") {})) { Plans.due = null }
    }
}
