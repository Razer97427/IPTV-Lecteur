package com.iptvlecteur.tv

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

/** Lecteur plein écran ExoPlayer : décodeurs de l'appareil (AC-3 / E-AC-3 compris). CH+/CH− zappent entre les chaînes. */
@Composable
fun PlayerScreen(url: String, title: String, zap: List<Item>?, zapIndex: Int, kind: Kind?, item: Item?, liveUrl: (Item) -> String) {
    val ctx = LocalContext.current
    var index by remember { mutableIntStateOf(zapIndex) }
    var name by remember { mutableStateOf(title) }
    var banner by remember { mutableStateOf(true) }
    var err by remember { mutableStateOf<String?>(null) }
    val player = remember {
        ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).build().apply {
            if (url.startsWith("remote://")) {
                val cfg = StoreCfg.load(ctx)
                val name = url.removePrefix("remote://")
                setMediaSource(androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(androidx.media3.datasource.DataSource.Factory { RemoteDataSource(cfg, name) }).createMediaSource(MediaItem.fromUri(url)))
            } else setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
            // reprise là où on s'était arrêté
            if (kind != null) Library.posFor(url).takeIf { it > 10_000 }?.let { seekTo(it) }
        }
    }
    DisposableEffect(Unit) {
        val l = object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) { err = (e.cause?.message ?: e.message ?: e.errorCodeName) }
            override fun onPlaybackStateChanged(state: Int) { if (state == androidx.media3.common.Player.STATE_READY) err = null }
        }
        player.addListener(l)
        onDispose {
            if (kind != null && item != null) Library.record(kind, item, title, url, player.currentPosition, player.duration.coerceAtLeast(0))
            player.removeListener(l); player.release()
        }
    }
    fun zapBy(d: Int) {
        val l = zap ?: return
        if (l.isEmpty()) return
        index = (index + d + l.size) % l.size
        val c = l[index]
        name = c.name
        banner = true
        player.setMediaItem(MediaItem.fromUri(liveUrl(c)))
        player.prepare()
        player.playWhenReady = true
    }
    // position sauvegardée toutes les 15 s, au cas où l'app serait fermée pendant la lecture
    LaunchedEffect(Unit) { while (kind != null && item != null) { delay(15_000); Library.record(kind, item, title, url, player.currentPosition, player.duration.coerceAtLeast(0)) } }
    LaunchedEffect(name, banner) { if (banner) { delay(3000); banner = false } }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        Modifier.fillMaxSize().focusRequester(focus).focusTarget().onPreviewKeyEvent { e ->
            if (zap == null || e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (e.nativeKeyEvent.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { zapBy(-1); true }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { zapBy(1); true }
                else -> false
            }
        }
    ) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { PlayerView(it).apply { this.player = player; useController = true; controllerShowTimeoutMs = 4000 } })
        err?.let { Text("Lecture impossible : $it", color = Color(0xFFFFB4AB), fontSize = 18.sp, modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000)).padding(16.dp)) }
        if (banner) Text(name, color = Color.White, fontSize = 22.sp, modifier = Modifier.align(Alignment.TopStart).padding(32.dp).background(Color(0x99000000)).padding(horizontal = 14.dp, vertical = 8.dp))
    }
}
