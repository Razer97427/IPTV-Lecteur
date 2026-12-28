package com.iptvlecteur.tv

import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

/** PlayerView qui laisse l'app traiter d'abord les touches de la télécommande. */
private class TvPlayerView(ctx: Context) : PlayerView(ctx) {
    var onKey: (KeyEvent) -> Boolean = { false }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean = onKey(e) || super.dispatchKeyEvent(e)
}

/**
 * Lecteur plein écran ExoPlayer : décodeurs de l'appareil (AC-3 / E-AC-3 compris).
 * Direct : haut/bas ou CH+/CH− changent de chaîne. Film : gauche/droite avancent ou reculent, OK affiche les commandes.
 */
@Composable
fun PlayerScreen(url: String, title: String, zap: List<Item>?, zapIndex: Int, kind: Kind?, item: Item?, fromStart: Boolean, onEnded: () -> Unit, onNext: () -> Unit, liveUrl: (Item) -> String) {
    val ctx = LocalContext.current
    val live = zap != null
    var index by remember { mutableIntStateOf(zapIndex) }
    var name by remember { mutableStateOf(title) }
    var banner by remember { mutableIntStateOf(1) } // augmente à chaque affichage du bandeau
    var showBanner by remember { mutableStateOf(true) }
    var seek by remember { mutableStateOf("") }
    var seekTick by remember { mutableIntStateOf(0) }
    var err by remember { mutableStateOf<PlaybackException?>(null) }
    var tries by remember { mutableIntStateOf(0) }
    val ended by rememberUpdatedState(onEnded)
    val player = remember {
        ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build().apply {
            if (url.startsWith("remote://")) {
                val cfg = StoreCfg.load(ctx)
                val file = url.removePrefix("remote://")
                setMediaSource(androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(androidx.media3.datasource.DataSource.Factory { RemoteDataSource(cfg, file) }).createMediaSource(MediaItem.fromUri(url)))
            } else setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
            // reprise là où on s'était arrêté
            if (kind != null && !fromStart) Library.posFor(url).takeIf { it > 10_000 }?.let { seekTo(it) }
        }
    }
    fun record() { if (kind != null && item != null) Library.record(kind, item, title, url, player.currentPosition, player.duration.coerceAtLeast(0)) }
    DisposableEffect(Unit) {
        val l = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { err = e }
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
        if (err != null && live && tries < 5) { tries++; delay(1500L * tries); player.seekToDefaultPosition(); player.prepare() }
    }
    LaunchedEffect(index) { if (live) { delay(8000); zap?.getOrNull(index)?.let { Library.touchLive(it) } } }
    // position sauvegardée toutes les 15 s, au cas où l'app serait fermée pendant la lecture
    LaunchedEffect(Unit) { while (!live) { delay(15_000); record() } }
    LaunchedEffect(banner) { showBanner = true; delay(4000); showBanner = false }
    LaunchedEffect(seekTick) { if (seekTick > 0) { delay(1500); seek = "" } }

    fun zapBy(d: Int) {
        val l = zap ?: return
        if (l.isEmpty()) return
        index = (index + d + l.size) % l.size
        val c = l[index]
        name = c.name; banner++; err = null; tries = 0
        player.setMediaItem(MediaItem.fromUri(liveUrl(c)))
        player.prepare()
        player.playWhenReady = true
    }

    fun seekBy(e: KeyEvent, dir: Int) {
        val dur = player.duration
        if (dur <= 0) return
        // touche maintenue : on accélère
        val step = when { e.repeatCount > 30 -> 60_000L; e.repeatCount > 8 -> 30_000L; else -> 10_000L }
        val to = (player.currentPosition + dir * step).coerceIn(0, (dur - 1000).coerceAtLeast(0))
        player.seekTo(to)
        seek = (if (dir > 0) "▶▶  " else "◀◀  ") + hms(to) + " / " + hms(dur); seekTick++
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
            TvPlayerView(c).apply {
                this.player = player
                keepScreenOn = true
                controllerShowTimeoutMs = 4000
                controllerAutoShow = !live
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                setShowSubtitleButton(true)
                setShowPreviousButton(false); setShowNextButton(false)
                isFocusable = true; isFocusableInTouchMode = true
                hideController()
                onKey = k@{ e ->
                    val down = e.action == KeyEvent.ACTION_DOWN
                    val open = isControllerFullyVisible
                    when (e.keyCode) {
                        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (live) { if (down) zapBy(-1); return@k true }
                        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (live) { if (down) zapBy(1); return@k true }
                        KeyEvent.KEYCODE_MEDIA_NEXT -> if (kind == Kind.SERIES) { if (down && e.repeatCount == 0) onNext(); return@k true }
                        KeyEvent.KEYCODE_DPAD_UP -> if (live && !open) { if (down) zapBy(-1); return@k true }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (live && !open) { if (down) zapBy(1); return@k true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (!live && !open) { if (down) seekBy(e, -1); return@k true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (!live && !open) { if (down) seekBy(e, 1); return@k true }
                        KeyEvent.KEYCODE_BACK -> if (open) { if (down) { hideController(); requestFocus() }; return@k true }
                    }
                    false
                }
                post { requestFocus() }
            }
        })
        err?.let { e ->
            val t = if (live && tries < 5) "Flux interrompu, nouvelle tentative…" else "Lecture impossible : ${e.cause?.message ?: e.message ?: e.errorCodeName}"
            Text(t, color = Color(0xFFFFB4AB), fontSize = 18.sp, modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000), RoundedCornerShape(10.dp)).padding(16.dp))
        }
        if (seek.isNotEmpty()) Text(seek, color = Color.White, fontSize = 24.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 60.dp).background(Color(0xB3000000), RoundedCornerShape(12.dp)).padding(horizontal = 20.dp, vertical = 10.dp))
        if (showBanner) Text(if (live) "${index + 1}   $name" else name, color = Color.White, fontSize = 20.sp, modifier = Modifier.align(Alignment.TopStart).padding(28.dp).background(Color(0xB3000000), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 8.dp))
    }
}
