package com.iptvlecteur.tv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit

data class Update(val version: String, val url: String, val notes: String)

/**
 * Mises à jour : on regarde les releases GitHub dont le tag commence par « tv-v » (celles de cette app,
 * à ne pas confondre avec les « v… » de l'app Tauri) et on prend l'APK joint.
 */
object Updater {
    private const val REPO = "Razer97427/IPTV-Lecteur"
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun current(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    private fun parts(v: String) = v.removePrefix("v").split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }

    fun newer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** La plus récente release plus récente que la version installée, ou null. */
    suspend fun check(ctx: Context): Update? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases?per_page=30")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "IPTV-Lecteur-TV").build()
        val arr = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("GitHub a répondu ${r.code}")
            JSONArray(r.body.string())
        }
        var best: Update? = null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val tag = o.optString("tag_name")
            if (!tag.startsWith("tv-v") || o.optBoolean("draft") || o.optBoolean("prerelease")) continue
            val ver = tag.removePrefix("tv-v")
            val assets = o.optJSONArray("assets") ?: continue
            var apk = ""
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                if (a.optString("name").endsWith(".apk")) { apk = a.optString("browser_download_url"); break }
            }
            if (apk.isEmpty()) continue
            if (best == null || newer(ver, best.version)) best = Update(ver, apk, o.optString("body"))
        }
        best?.takeIf { newer(it.version, current(ctx)) }
    }

    /** Télécharge l'APK dans le cache de l'app, en rendant compte de la progression (0..1). */
    suspend fun download(ctx: Context, u: Update, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "update").also { it.mkdirs(); it.listFiles()?.forEach { f -> f.delete() } }
        val out = File(dir, "IPTV-Lecteur-TV-${u.version}.apk")
        http.newCall(Request.Builder().url(u.url).header("User-Agent", "IPTV-Lecteur-TV").build()).execute().use { r ->
            if (!r.isSuccessful) error("Téléchargement refusé (${r.code})")
            val total = r.body.contentLength().coerceAtLeast(1)
            var done = 0L
            r.body.byteStream().use { input -> out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = input.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; progress(done.toFloat() / total) }
            } }
        }
        out
    }

    /** Lance l'installation ; renvoie false si Android demande d'abord d'autoriser l'installation depuis cette app. */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
