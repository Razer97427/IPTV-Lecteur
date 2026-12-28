package com.iptvlecteur.tv

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

data class DlRec(val id: String, val title: String, val url: String, val icon: String, val file: String, val total: Long = 0, val done: Long = 0, val state: String = "queued", val error: String = "", val remote: Boolean = false, /** Fin prévue d'un enregistrement (ms). */ val until: Long = 0)

/** Téléchargements avec pause et reprise (stockage de l'appareil). */
object Downloads {
    val recs = mutableStateListOf<DlRec>()
    private lateinit var app: Context
    private lateinit var dir: File
    private lateinit var index: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    private val slots = Semaphore(2)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()

    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        app = ctx.applicationContext
        dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "downloads").also { it.mkdirs() }
        index = File(dir.parentFile, "downloads.json")
        runCatching {
            val a = JSONArray(index.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val st = o.optString("state").let { if (it == "downloading" || it == "queued") "paused" else if (it == "recording") "done" else it }
                recs += DlRec(o.getString("id"), o.getString("title"), o.getString("url"), o.optString("icon"), o.getString("file"), o.optLong("total"), o.optLong("done"), st, o.optString("error"), o.optBoolean("remote"), o.optLong("until"))
            }
        }
    }

    private fun save() {
        val a = JSONArray()
        recs.forEach { a.put(JSONObject().put("id", it.id).put("title", it.title).put("url", it.url).put("icon", it.icon).put("file", it.file).put("total", it.total).put("done", it.done).put("state", it.state).put("error", it.error).put("remote", it.remote).put("until", it.until)) }
        runCatching { index.writeText(a.toString()) }
    }

    private fun upd(id: String, f: (DlRec) -> DlRec) {
        val i = recs.indexOfFirst { it.id == id }
        if (i >= 0) recs[i] = f(recs[i])
    }

    fun fileOf(r: DlRec) = File(dir, r.file)

    fun start(title: String, url: String, icon: String, ext: String) {
        if (recs.any { it.url == url && it.state != "error" }) return
        val id = java.util.UUID.randomUUID().toString().take(8)
        val safe = title.map { if (it.isLetterOrDigit() || it in " -_.") it else ' ' }.joinToString("").trim().take(70)
        val rec = DlRec(id, title, url, icon, "$safe [$id].$ext", remote = StoreCfg.load(app).remote)
        recs.add(0, rec)
        save()
        run(id)
    }

    fun pause(id: String) { jobs[id]?.cancel() }

    fun resume(id: String) {
        val r = recs.firstOrNull { it.id == id } ?: return
        if (r.until > 0) return // un direct passé ne se reprend pas
        if (r.state == "paused" || r.state == "error") { upd(id) { it.copy(state = "queued", error = "") }; run(id) }
    }

    fun remove(id: String) {
        jobs[id]?.cancel()
        val r = recs.firstOrNull { it.id == id } ?: return
        scope.launch {
            fileOf(r).delete(); File(dir, r.file + ".part").delete()
            if (r.remote) runCatching { RemoteStore(StoreCfg.load(app)).use { it.delete(r.file) } }
        }
        recs.removeAll { it.id == id }
        save()
    }

    private class DiskException(m: String) : Exception(m)

    /** Enregistre une chaîne jusqu'à l'heure dite ; une coupure du flux est reprise dans le même fichier. */
    fun record(title: String, url: String, icon: String, until: Long, onEnd: () -> Unit) {
        val id = java.util.UUID.randomUUID().toString().take(8)
        val safe = title.map { if (it.isLetterOrDigit() || it in " -_.") it else ' ' }.joinToString("").trim().take(70)
        val rec = DlRec(id, title, url, icon, "$safe [$id].ts", state = "recording", remote = StoreCfg.load(app).remote, until = until)
        recs.add(0, rec); save()
        jobs[id] = scope.launch {
            var err = ""; var done = 0L
            try {
                val store = if (rec.remote) RemoteStore(StoreCfg.load(app)) else null
                try {
                    store?.mkdirs()
                    val out: Sink = store?.writer(rec.file, 0) ?: java.io.FileOutputStream(File(dir, rec.file)).let { o -> object : Sink { override fun write(b: ByteArray, off: Int, len: Int) = o.write(b, off, len); override fun close() = o.close() } }
                    out.use {
                        val buf = ByteArray(64 * 1024); var last = 0L
                        while (System.currentTimeMillis() < until) {
                            try {
                                http.newCall(Request.Builder().url(url).header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20").build()).execute().use { r ->
                                    if (!r.isSuccessful) error("Le serveur a répondu ${r.code}")
                                    val src = r.body.byteStream()
                                    while (System.currentTimeMillis() < until) {
                                        currentCoroutineContext().ensureActive()
                                        val n = src.read(buf); if (n < 0) break
                                        try { out.write(buf, 0, n) } catch (e: java.io.IOException) { throw DiskException("Écriture impossible : ${e.message}") }
                                        done += n; err = ""
                                        val now = System.currentTimeMillis()
                                        if (now - last > 1000) {
                                            last = now
                                            if (store == null && dir.usableSpace < 300L shl 20) throw DiskException("Mémoire de l'appareil pleine")
                                            val d = done; withContext(Dispatchers.Main) { upd(id) { it.copy(done = d) } }
                                        }
                                    }
                                }
                            } catch (e: CancellationException) { throw e } catch (e: DiskException) { throw e } catch (e: Exception) { err = e.message ?: "Flux interrompu" }
                            if (System.currentTimeMillis() < until) delay(3000)
                        }
                    }
                } finally { store?.close() }
            } catch (e: CancellationException) { /* arrêté à la main : on garde ce qui est enregistré */ } catch (e: Exception) { err = e.message ?: "Erreur" }
            withContext(NonCancellable + Dispatchers.Main) {
                val d = done
                upd(id) { if (d > 0) it.copy(done = d, total = d, state = "done", error = err) else it.copy(state = "error", error = err.ifEmpty { "Rien n'a été reçu" }) }
                save(); onEnd()
            }
        }
    }

    private fun run(id: String) {
        jobs[id] = scope.launch {
            try {
                slots.withPermit { download(id) }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { withContext(Dispatchers.Main) { upd(id) { if (it.state == "done") it else it.copy(state = "paused") }; save() } }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { upd(id) { it.copy(state = "error", error = e.message ?: "Erreur") }; save() }
            }
        }
    }

    private suspend fun download(id: String) {
        val rec = recs.first { it.id == id }
        if (rec.remote) downloadRemote(rec) else downloadLocal(rec)
    }

    private suspend fun downloadRemote(rec: DlRec) {
        val id = rec.id
        RemoteStore(StoreCfg.load(app)).use { store ->
            store.mkdirs()
            val have = store.size(rec.file).coerceAtLeast(0)
            val req = Request.Builder().url(rec.url).header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20").apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) error("Le serveur a répondu ${r.code}")
                var offset = if (r.code == 206) have else 0L
                val total = (r.body.contentLength().takeIf { it > 0 } ?: 0L) + offset
                withContext(Dispatchers.Main) { upd(id) { it.copy(state = "downloading", total = total, done = offset) } }
                store.writer(rec.file, offset).use { out ->
                    val buf = ByteArray(64 * 1024)
                    val src = r.body.byteStream()
                    var last = System.currentTimeMillis()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        offset += n
                        val now = System.currentTimeMillis()
                        if (now - last > 500) { last = now; val d = offset; withContext(Dispatchers.Main) { upd(id) { it.copy(done = d) } } }
                    }
                }
                withContext(Dispatchers.Main) { upd(id) { it.copy(done = offset, total = offset, state = "done") }; save() }
            }
        }
    }

    private suspend fun downloadLocal(rec: DlRec) {
        val id = rec.id
        val part = File(dir, rec.file + ".part")
        var offset = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(rec.url).header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20").apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("Le serveur a répondu ${r.code}")
            val resumed = r.code == 206
            if (!resumed) offset = 0
            val total = (r.body.contentLength().takeIf { it > 0 } ?: 0L) + offset
            withContext(Dispatchers.Main) { upd(id) { it.copy(state = "downloading", total = total, done = offset) } }
            RandomAccessFile(part, "rw").use { f ->
                if (!resumed) f.setLength(0)
                f.seek(offset)
                val buf = ByteArray(64 * 1024)
                val src = r.body.byteStream()
                var done = offset
                var last = System.currentTimeMillis()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = src.read(buf)
                    if (n < 0) break
                    f.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - last > 500) { last = now; withContext(Dispatchers.Main) { upd(id) { it.copy(done = done) } } }
                }
                withContext(Dispatchers.Main) { upd(id) { it.copy(done = done, total = done) } }
            }
        }
        part.renameTo(File(dir, rec.file))
        withContext(Dispatchers.Main) { upd(id) { it.copy(state = "done") }; save() }
    }
}
