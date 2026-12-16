package com.iptvlecteur.app

import android.os.Bundle
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge

class MainActivity : TauriActivity() {
  private var nativePlayer: NativePlayer? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  // Lecteur Android natif (ExoPlayer), proposé à la page web sous window.IPTVNative
  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    val np = NativePlayer(this, webView)
    nativePlayer = np
    webView.addJavascriptInterface(np, "IPTVNative")
    // la WebView n'est rattachée à la fenêtre qu'ensuite : on ajoute la surface vidéo derrière elle à ce moment-là
    webView.post { np.install() }
  }

  override fun onDestroy() {
    nativePlayer?.destroy()
    super.onDestroy()
  }
}
