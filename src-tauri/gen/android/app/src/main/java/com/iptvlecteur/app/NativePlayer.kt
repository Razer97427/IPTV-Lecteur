package com.iptvlecteur.app

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lecteur Android natif (Media3 / ExoPlayer), exposé à la page web sous `window.IPTVNative`.
 * Il utilise les décodeurs matériels de l'appareil (AC-3, E-AC-3, MP2, HEVC…) que la WebView ne sait pas employer.
 * La vidéo est affichée derrière la WebView (rendue transparente par la page pendant la lecture) ;
 * l'état est renvoyé à la page par `window.__iptvNative(json)`.
 */
class NativePlayer(private val activity: Activity, private val webView: WebView) {
  private val main = Handler(Looper.getMainLooper())
  private var player: ExoPlayer? = null
  private var view: PlayerView? = null
  private var gen = 0
  private var userAgent = ""

  private val ticker = object : Runnable {
    override fun run() {
      push("tick")
      main.postDelayed(this, 500)
    }
  }

  /** Ajoute la surface vidéo derrière la WebView. À appeler une fois la WebView attachée à la fenêtre. */
  fun install() {
    val parent = webView.parent as? ViewGroup ?: return
    val pv = PlayerView(activity).apply {
      useController = false
      setShutterBackgroundColor(Color.BLACK)
      setKeepContentOnPlayerReset(false)
      resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
      visibility = View.GONE
      layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
    parent.addView(pv, 0)
    view = pv
    webView.setBackgroundColor(Color.TRANSPARENT)
  }

  @JavascriptInterface
  fun available(): Boolean = view != null

  /** format : "hls" | "ts" | autre (fichier) ; startMs : position de reprise ; resize : 0 ajusté, 1 remplir, 2 étirer. */
  @JavascriptInterface
  fun load(url: String, format: String, ua: String, startMs: Long, resize: Int) {
    main.post {
      release(false)
      val pv = view ?: return@post
      userAgent = ua
      val myGen = ++gen
      val ds = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(25000)
      if (ua.isNotBlank()) ds.setUserAgent(ua)
      val rf = DefaultRenderersFactory(activity)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        .setEnableDecoderFallback(true)
      val p = ExoPlayer.Builder(activity, rf)
        .setMediaSourceFactory(DefaultMediaSourceFactory(activity).setDataSourceFactory(ds))
        .build()
      val item = MediaItem.Builder().setUri(url).apply {
        if (format == "hls") setMimeType(MimeTypes.APPLICATION_M3U8)
      }.build()
      p.addListener(object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) { if (myGen == gen) push("state") }
        override fun onIsPlayingChanged(isPlaying: Boolean) { if (myGen == gen) push("state") }
        override fun onTracksChanged(tracks: Tracks) { if (myGen == gen) push("tracks") }
        override fun onPlayerError(error: PlaybackException) {
          if (myGen != gen) return
          val o = JSONObject()
          o.put("k", "error")
          o.put("code", error.errorCode)
          o.put("name", error.errorCodeName)
          o.put("msg", error.message ?: "")
          emit(o)
        }
      })
      pv.player = p
      pv.resizeMode = resizeMode(resize)
      pv.visibility = View.VISIBLE
      p.setMediaItem(item)
      if (startMs > 0) p.seekTo(startMs)
      p.playWhenReady = true
      p.prepare()
      player = p
      main.removeCallbacks(ticker)
      main.postDelayed(ticker, 500)
    }
  }

  @JavascriptInterface fun play() { main.post { player?.play() } }
  @JavascriptInterface fun pause() { main.post { player?.pause() } }
  @JavascriptInterface fun seek(ms: Long) { main.post { player?.seekTo(ms.coerceAtLeast(0)) } }
  @JavascriptInterface fun setRate(rate: Float) { main.post { player?.playbackParameters = PlaybackParameters(rate) } }
  @JavascriptInterface fun setResize(mode: Int) { main.post { view?.resizeMode = resizeMode(mode) } }
  @JavascriptInterface fun setVolume(v: Float) { main.post { player?.volume = v.coerceIn(0f, 1f) } }
  @JavascriptInterface fun stop() { main.post { release(true) } }

  /** Choisit la piste audio (index renvoyé dans la liste « tracks »). */
  @JavascriptInterface
  fun selectAudio(index: Int) {
    main.post {
      val p = player ?: return@post
      var i = 0
      for (g in p.currentTracks.groups) {
        if (g.type != C.TRACK_TYPE_AUDIO) continue
        if (i == index) {
          p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
          break
        }
        i++
      }
      push("tracks")
    }
  }

  private fun resizeMode(m: Int) = when (m) {
    1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
  }

  private fun release(hide: Boolean) {
    main.removeCallbacks(ticker)
    gen++
    view?.player = null
    player?.release()
    player = null
    if (hide) view?.visibility = View.GONE
  }

  fun destroy() { main.post { release(true) } }

  private fun push(kind: String) {
    val p = player ?: return
    val o = JSONObject()
    o.put("k", kind)
    o.put("st", when (p.playbackState) {
      Player.STATE_BUFFERING -> "buffering"
      Player.STATE_READY -> "ready"
      Player.STATE_ENDED -> "ended"
      else -> "idle"
    })
    o.put("playing", p.isPlaying)
    o.put("want", p.playWhenReady)
    o.put("pos", p.currentPosition)
    o.put("dur", if (p.duration == C.TIME_UNSET) -1 else p.duration)
    o.put("buf", p.bufferedPosition)
    o.put("rate", p.playbackParameters.speed.toDouble())
    if (kind == "tracks") o.put("audio", audioTracks(p))
    emit(o)
  }

  private fun audioTracks(p: ExoPlayer): JSONArray {
    val arr = JSONArray()
    for (g in p.currentTracks.groups) {
      if (g.type != C.TRACK_TYPE_AUDIO || g.length == 0) continue
      val f = g.getTrackFormat(0)
      val t = JSONObject()
      t.put("lang", f.language ?: "")
      t.put("label", f.label ?: "")
      t.put("codec", codecName(f.sampleMimeType))
      t.put("ch", f.channelCount)
      t.put("sel", g.isSelected)
      t.put("ok", g.isSupported)
      arr.put(t)
    }
    return arr
  }

  private fun codecName(m: String?) = when (m) {
    MimeTypes.AUDIO_AC3 -> "AC-3"
    MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3"
    MimeTypes.AUDIO_AAC -> "AAC"
    MimeTypes.AUDIO_MPEG -> "MP3"
    MimeTypes.AUDIO_MPEG_L2 -> "MP2"
    MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
    MimeTypes.AUDIO_OPUS -> "Opus"
    else -> m ?: ""
  }

  private fun emit(o: JSONObject) {
    val js = "window.__iptvNative&&window.__iptvNative(" + JSONObject.quote(o.toString()) + ")"
    webView.post { webView.evaluateJavascript(js, null) }
  }
}
