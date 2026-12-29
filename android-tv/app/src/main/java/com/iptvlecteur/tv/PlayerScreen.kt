package com.iptvlecteur.tv

import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** PlayerView qui laisse l'app traiter d'abord les touches de la télécommande. */
private class TvPlayerView(ctx: Context) : PlayerView(ctx) {
    var onKey: (KeyEvent) -> Boolean = { false }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean = onKey(e) || super.dispatchKeyEvent(e)
}

/** Arrêt automatique de la lecture. */
object SleepTimer {
    /** Heure d'arrêt en ms (0 : pas de minuterie). */
    var at by mutableLongStateOf(0L)
    /** S'arrêter à la fin du film ou de l'épisode en cours. */
    var atEnd by mutableStateOf(false)
    fun set(min: Int) { atEnd = false; at = if (min == 0) 0 else System.currentTimeMillis() + min * 60_000L }
}

/** Erreur de lecture dite simplement ; le code reste entre parenthèses pour pouvoir chercher. */
private fun playError(e: PlaybackException, live: Boolean): String {
    val http = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
    return when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Le serveur ne répond pas. Vérifie la connexion internet."
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> if (http == 401 || http == 403) "Accès refusé par le serveur : abonnement expiré ou déjà utilisé sur un autre appareil. ($http)" else if (live) "Cette chaîne ne répond pas pour le moment. ($http)" else "Cette vidéo n'est pas disponible sur le serveur. ($http)"
        in 3000..3999 -> if (live) "Cette chaîne ne diffuse rien pour le moment. (${e.errorCode})" else "Ce fichier est illisible. (${e.errorCode})"
        in 4000..4999 -> "Cet appareil ne sait pas décoder cette vidéo. (${e.errorCode})"
        else -> "Lecture impossible. (${e.errorCodeName})"
    }
}

private fun language(code: String): String {
    val l = Locale.forLanguageTag(code)
    return l.getDisplayLanguage(Locale.FRENCH).ifEmpty { code }.replaceFirstChar { it.uppercase() }
}

/**
 * Lecteur plein écran ExoPlayer : décodeurs de l'appareil (AC-3 / E-AC-3 compris).
 * Direct : haut/bas ou CH+/CH− changent de chaîne, OK ouvre la liste, droite les options.
 * Film : gauche/droite avancent ou reculent, OK affiche les commandes, haut ouvre les options.
 */
@Composable
fun PlayerScreen(api: Xtream, url: String, title: String, zap: List<Item>?, zapIndex: Int, kind: Kind?, item: Item?, fromStart: Boolean, startAt: Long, onEnded: () -> Unit, onNext: () -> Unit) {
    val ctx = LocalContext.current
    val live = zap != null
    val retry = live || startAt > 0
    var index by remember { mutableIntStateOf(zapIndex) }
    var name by remember { mutableStateOf(title) }
    var banner by remember { mutableIntStateOf(1) } // augmente à chaque affichage du bandeau
    var showBanner by remember { mutableStateOf(true) }
    var seek by remember { mutableStateOf("") }
    var seekTick by remember { mutableIntStateOf(0) }
    var err by remember { mutableStateOf<PlaybackException?>(null) }
    var tries by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf("") } // "" | list | options
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var sleepSoon by remember { mutableStateOf(false) }
    val ended by rememberUpdatedState(onEnded)
    val next by rememberUpdatedState(onNext)
    val player = remember {
        val b = Prefs.buffer * 1000
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(minOf(b, 50_000).coerceAtLeast(b), b, if (b >= 120_000) 5_000 else 2_500, if (b >= 120_000) 10_000 else 5_000).build()
        ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).setLoadControl(load).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build().apply {
            trackSelectionParameters = trackSelectionParameters.buildUpon().apply {
                when (Prefs.audio) { "fr" -> setPreferredAudioLanguages("fr", "fra", "fre"); "en" -> setPreferredAudioLanguages("en", "eng") }
                when (Prefs.sub) { "fr" -> setPreferredTextLanguages("fr", "fra", "fre"); "en" -> setPreferredTextLanguages("en", "eng"); else -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true) }
            }.build()
            if (url.startsWith("remote://")) {
                val cfg = StoreCfg.load(ctx)
                val file = url.removePrefix("remote://")
                setMediaSource(androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(androidx.media3.datasource.DataSource.Factory { RemoteDataSource(cfg, file) }).createMediaSource(MediaItem.fromUri(url)))
            } else setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
            if (startAt > 0) seekTo(startAt)
            // reprise là où on s'était arrêté
            if (kind != null && !fromStart) Library.posFor(url).takeIf { it > 10_000 }?.let { seekTo(it) }
        }
    }
    fun record() { if (kind != null && item != null) Library.record(kind, item, title, url, player.currentPosition, player.duration.coerceAtLeast(0)) }
    DisposableEffect(Unit) {
        val l = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { err = e }
            override fun onTracksChanged(t: Tracks) { tracks = t }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) { err = null; tries = 0 }
                if (state == Player.STATE_ENDED && !live) ended()
            }
        }
        player.addListener(l)
        // app mise en arrière-plan : on ne garde ni le son ni la connexion du direct
        val life = (ctx as? ComponentActivity)?.lifecycle
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) { record(); if (live) player.stop() else player.pause() }
            if (e == Lifecycle.Event.ON_START && live && player.playbackState == Player.STATE_IDLE) { player.seekToDefaultPosition(); player.prepare() }
        }
        life?.addObserver(obs)
        onDispose { life?.removeObserver(obs); record(); player.removeListener(l); player.release() }
    }
    // coupure du direct : on relance tout seul, cinq fois au plus
    LaunchedEffect(err) {
        // replay : le serveur répond parfois 502 le temps de se mettre en route ; on reprend au même endroit
        if (err != null && retry && tries < 5) { tries++; delay(1500L * tries); if (live) player.seekToDefaultPosition(); player.prepare() }
    }
    LaunchedEffect(index) { if (live) { delay(8000); zap?.getOrNull(index)?.let { Library.touchLive(it) } } }
    // position sauvegardée toutes les 15 s, au cas où l'app serait fermée pendant la lecture
    LaunchedEffect(Unit) { while (!live) { delay(15_000); record() } }
    LaunchedEffect(banner) { showBanner = true; delay(5000); showBanner = false }
    LaunchedEffect(seekTick) { if (seekTick > 0) { delay(1500); seek = "" } }
    LaunchedEffect(SleepTimer.at) {
        sleepSoon = false
        val at = SleepTimer.at
        if (at > 0) { delay((at - System.currentTimeMillis() - 60_000).coerceAtLeast(0)); sleepSoon = true }
    }

    fun zapTo(i: Int) {
        val c = zap?.getOrNull(i) ?: return
        index = i
        name = c.name; banner++; err = null; tries = 0
        player.setMediaItem(MediaItem.fromUri(api.liveUrl(c)))
        player.prepare()
        player.playWhenReady = true
    }
    fun zapBy(d: Int) { val n = zap?.size ?: 0; if (n > 0) zapTo((index + d + n) % n) }

    fun seekBy(e: KeyEvent, dir: Int) {
        val dur = player.duration
        if (dur <= 0) return
        // touche maintenue : on accélère
        val step = when { e.repeatCount > 30 -> 60_000L; e.repeatCount > 8 -> 30_000L; else -> 10_000L }
        val to = (player.currentPosition + dir * step).coerceIn(0, (dur - 1000).coerceAtLeast(0))
        player.seekTo(to)
        seek = (if (dir > 0) "+  " else "−  ") + hms(to) + " / " + hms(dur); seekTick++
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
            TvPlayerView(c).apply {
                this.player = player
                keepScreenOn = true
                useController = !live
                controllerShowTimeoutMs = 4000
                controllerAutoShow = !live
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                setShowSubtitleButton(true)
                setShowPreviousButton(false); setShowNextButton(false)
                isFocusable = true; isFocusableInTouchMode = true
                if (!live) hideController()
                onKey = k@{ e ->
                    val down = e.action == KeyEvent.ACTION_DOWN
                    val once = down && e.repeatCount == 0
                    val open = !live && isControllerFullyVisible
                    val code = e.keyCode
                    val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (sleepSoon && ok) { if (once) SleepTimer.set(30); return@k true }
                    if (live && ok) { if (once) panel = "list"; return@k true }
                    when (code) {
                        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { if (once) panel = "options"; return@k true }
                        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (live) { if (down) zapBy(-1); return@k true }
                        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (live) { if (down) zapBy(1); return@k true }
                        KeyEvent.KEYCODE_MEDIA_NEXT -> if (kind == Kind.SERIES) { if (once) next(); return@k true }
                        KeyEvent.KEYCODE_DPAD_UP -> if (live) { if (down) zapBy(-1); return@k true } else if (!open) { if (once) panel = "options"; return@k true }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (live) { if (down) zapBy(1); return@k true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (live) { if (once) panel = "list"; return@k true } else if (!open) { if (down) seekBy(e, -1); return@k true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (live) { if (once) panel = "options"; return@k true } else if (!open) { if (down) seekBy(e, 1); return@k true }
                        KeyEvent.KEYCODE_BACK -> if (open) { if (down) { hideController(); requestFocus() }; return@k true }
                    }
                    false
                }
                findViewById<android.widget.ProgressBar>(androidx.media3.ui.R.id.exo_buffering)?.indeterminateTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.run { setPlayedColor(android.graphics.Color.WHITE); setScrubberColor(android.graphics.Color.WHITE) }
                post { requestFocus() }
            }
        }, update = { v ->
            v.resizeMode = when (Prefs.resize) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; 2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
            v.subtitleView?.setApplyEmbeddedFontSizes(false)
            v.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * Prefs.subSize / 100f)
        })
        err?.let { e ->
            val t = if (retry && tries < 5) "Flux interrompu, nouvelle tentative…" else playError(e, live)
            Text(t, color = Color(0xFFFFB4AB), fontSize = 18.sp, modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000), RoundedCornerShape(10.dp)).padding(16.dp))
        }
        if (seek.isNotEmpty()) Text(seek, color = Color.White, fontSize = 24.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 60.dp).background(Color(0xB3000000), RoundedCornerShape(12.dp)).padding(horizontal = 20.dp, vertical = 10.dp))
        if (showBanner && panel.isEmpty()) LiveBanner(api, if (live) zap?.getOrNull(index) else null, if (live) "${index + 1}   $name" else name, if (live) "OK : chaînes  ·  ▶ : options" else "▲ : langue, image, minuterie", Modifier.align(Alignment.TopStart))
        if (sleepSoon) Text("Arrêt dans une minute  ·  OK pour continuer 30 min", color = Color.White, fontSize = 18.sp, modifier = Modifier.align(Alignment.TopEnd).padding(28.dp).background(Color(0xCC000000), RoundedCornerShape(10.dp)).padding(14.dp))
    }
    when (panel) {
        "list" -> ChannelList(api, zap.orEmpty(), index, onClose = { panel = "" }) { panel = ""; if (it != index || err != null) zapTo(it) else banner++ }
        "options" -> OptionsPanel(player, tracks, live) { panel = "" }
    }
}

@Composable
private fun LiveBanner(api: Xtream, ch: Item?, name: String, hint: String, m: Modifier) {
    val progs = rememberNow(api, ch, 600)
    val f = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
    Column(m.padding(28.dp).widthIn(max = 620.dp).background(Color(0xCC000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        progs.take(2).forEachIndexed { i, p -> Text("${f.format(Date(p.start * 1000))}  ${p.title}", color = if (i == 0) Soft else Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Text(hint, color = Muted, fontSize = 12.sp)
    }
}

/** Programmes en cours et suivants d'une chaîne ; gardés en mémoire pour ne pas redemander à chaque passage. */
object NowCache {
    /** Réponse du fournisseur, complétée par le guide enregistré (ou l'inverse si « Mon guide d'abord »). */
    fun complete(api: Xtream, ch: Item, l: List<Programme>): List<Programme> {
        val g = GuideCache.next(api, ch).take(3)
        return if (Prefs.guideHomeFirst && Prefs.guideUrl.isNotEmpty()) fillGaps(g, l) else fillGaps(l, g)
    }
    private val m = java.util.Collections.synchronizedMap(HashMap<String, Pair<Long, List<Programme>>>())
    fun peek(api: Xtream, id: Int): List<Programme>? {
        val e = m["${api.id}:$id"] ?: return null
        val now = System.currentTimeMillis() / 1000
        val l = e.second.filter { it.stop > now }
        // plus rien en cours : la fiche est périmée ; une réponse vide est retentée au bout de 10 min
        return if (l.isNotEmpty() || now - e.first < 600) l else null
    }
    suspend fun get(api: Xtream, id: Int): List<Programme> = peek(api, id) ?: run {
        val l = try { api.shortEpg(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return emptyList() }
        m["${api.id}:$id"] = System.currentTimeMillis() / 1000 to l
        l
    }
}

@Composable
fun rememberNow(api: Xtream, ch: Item?, wait: Long): List<Programme> {
    var l by remember(ch?.id) { mutableStateOf(ch?.let { NowCache.peek(api, it.id) } ?: emptyList()) }
    LaunchedEffect(ch?.id) { if (ch != null && l.isEmpty()) { delay(wait); l = NowCache.get(api, ch.id) } }
    return if (ch == null) l else NowCache.complete(api, ch, l)
}

/** Liste des chaînes par-dessus le direct, avec ce qui passe en ce moment. */
@Composable
private fun ChannelList(api: Xtream, list: List<Item>, current: Int, onClose: () -> Unit, onPick: (Int) -> Unit) {
    val f = remember { FocusRequester() }
    TvDialog(onClose, Alignment.CenterStart, .25f) {
        val st = rememberLazyListState((current - 2).coerceAtLeast(0))
        // la fenêtre se met en place en deux temps : en fin de liste, il faut se replacer avant de sélectionner la chaîne en cours
        LaunchedEffect(Unit) { delay(80); st.scrollToItem((current - 2).coerceAtLeast(0)); delay(50); runCatching { f.requestFocus() } }
        LazyColumn(state = st, modifier = Modifier.width(430.dp).fillMaxHeight().background(Color(0xF20F0F12)), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(list, key = { _, c -> c.id }) { i, c ->
                val now = rememberNow(api, c, 350).firstOrNull()
                val s = RoundedCornerShape(10.dp)
                Row((if (i == current) Modifier.focusRequester(f) else Modifier).fillMaxWidth().height(62.dp).background(if (i == current) Chosen else Panel, s).tvFocus(s, zoom = 1.02f) { onPick(i) }.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${i + 1}", color = Muted, fontSize = 12.sp, modifier = Modifier.width(32.dp))
                    AsyncImage(model = c.icon, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.size(46.dp, 32.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (now != null) {
                            Text(now.title, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Progress((System.currentTimeMillis() / 1000 - now.start).toFloat() / (now.stop - now.start).coerceAtLeast(1))
                        }
                    }
                }
            }
        }
    }
}

/** Langue, sous-titres, image et arrêt automatique. */
@Composable
private fun OptionsPanel(player: ExoPlayer, tracks: Tracks, live: Boolean, onClose: () -> Unit) {
    val f = remember { FocusRequester() }
    fun choose(type: Int, g: Tracks.Group, i: Int) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
    }
    TvDialog(onClose, Alignment.CenterEnd, .25f) {
        LaunchedEffect(Unit) { delay(80); runCatching { f.requestFocus() } }
        LazyColumn(Modifier.width(360.dp).fillMaxHeight().background(Color(0xF20F0F12)), contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            fun LazyListScope.head(t: String) = item(key = "h$t") { Text(t, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp)) }
            head("Image")
            listOf("Adapter à l'écran", "Zoomer (sans bandes noires)", "Étirer").forEachIndexed { i, t -> item(key = "z$i") { MenuRow(t, Prefs.resize == i, if (i == 0) Modifier.focusRequester(f) else Modifier) { Prefs.changeResize(i) } } }
            fun rows(type: Int, prefix: String) = tracks.groups.filter { it.type == type }.forEachIndexed { gi, g ->
                for (i in 0 until g.length) if (g.isTrackSupported(i)) {
                    val x = g.getTrackFormat(i)
                    val label = listOfNotNull(x.language?.takeIf { it != "und" }?.let(::language), x.label, if (type == C.TRACK_TYPE_AUDIO && x.channelCount > 2) "${x.channelCount - 1}.1" else null).distinct().joinToString(" · ").ifEmpty { "Piste ${gi + 1}" }
                    item(key = "$prefix$gi-$i") { MenuRow(label, g.isTrackSelected(i)) { choose(type, g, i) } }
                }
            }
            if (tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) { head("Langue audio"); rows(C.TRACK_TYPE_AUDIO, "a") }
            head("Sous-titres")
            if (tracks.groups.none { it.type == C.TRACK_TYPE_TEXT }) item(key = "nosub") { Text("Aucun sous-titre dans ce flux.", color = Muted, fontSize = 13.sp) }
            else {
                item(key = "suboff") { MenuRow("Désactivés", tracks.groups.none { it.type == C.TRACK_TYPE_TEXT && it.isSelected }) { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build() } }
                rows(C.TRACK_TYPE_TEXT, "s")
            }
            head("Arrêt automatique")
            if (SleepTimer.at > 0) item(key = "left") { Text("Arrêt à " + SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(SleepTimer.at)), color = Soft, fontSize = 13.sp) }
            item(key = "t0") { MenuRow("Désactivé", SleepTimer.at == 0L && !SleepTimer.atEnd) { SleepTimer.set(0) } }
            if (!live) item(key = "tend") { MenuRow("À la fin de cette vidéo", SleepTimer.atEnd) { SleepTimer.set(0); SleepTimer.atEnd = true } }
            listOf(30, 60, 90, 120).forEach { m -> item(key = "t$m") { MenuRow("Dans $m minutes", false) { SleepTimer.set(m); onClose() } } }
        }
    }
}
