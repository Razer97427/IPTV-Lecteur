package com.iptvlecteur.tv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Rangée « À suivre » de l'écran d'accueil d'Android TV : les lectures en cours y apparaissent. */
object WatchNext {
    suspend fun sync(ctx: Context, hist: List<Hist>) = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 26) return@withContext
        runCatching {
            val cr = ctx.contentResolver
            cr.delete(TvContractCompat.WatchNextPrograms.CONTENT_URI, null, null) // ne touche que les entrées de cette app
            hist.take(8).forEach { h ->
                // l'adresse du flux contient les identifiants : on ne transmet qu'une empreinte
                val i = Intent(ctx, MainActivity::class.java).setAction("com.iptvlecteur.tv.RESUME").putExtra("resume", Library.mark(h.url)).putExtra("profile", Profiles.activeId)
                val p = WatchNextProgram.Builder()
                    .setType(if (h.kind == Kind.SERIES) TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE else TvContractCompat.WatchNextPrograms.TYPE_MOVIE)
                    .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                    .setLastEngagementTimeUtcMillis(h.at)
                    .setTitle(cleanTitle(h.item.name)).setDescription(h.title)
                    .setPosterArtUri(Uri.parse(h.item.icon)).setPosterArtAspectRatio(TvContractCompat.WatchNextPrograms.ASPECT_RATIO_MOVIE_POSTER)
                    .setLastPlaybackPositionMillis(h.pos.toInt()).setDurationMillis(h.dur.toInt())
                    .setIntentUri(Uri.parse(i.toUri(Intent.URI_INTENT_SCHEME))).setInternalProviderId(Library.mark(h.url)).build()
                cr.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, p.toContentValues())
            }
        }.onFailure { android.util.Log.w("WatchNext", it.javaClass.simpleName + " " + it.message) }
        Unit
    }
}
