package com.iptvlecteur.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/** Lecteur plein écran ExoPlayer : décodeurs de l'appareil (AC-3 / E-AC-3 compris). */
@Composable
fun PlayerScreen(url: String, title: String) {
    val ctx = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).build().apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { PlayerView(it).apply { this.player = player; useController = true; controllerShowTimeoutMs = 4000 } })
}
