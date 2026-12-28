package com.iptvlecteur.tv

import android.content.Context
import android.content.SharedPreferences
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.io.NfsFileInputStream
import com.emc.ecs.nfsclient.nfs.io.NfsFileOutputStream
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.io.Closeable
import java.util.EnumSet

/** Où enregistrer les téléchargements. store = "local" | "smb" | "nfs". */
data class StoreCfg(val store: String = "local", val host: String = "", val share: String = "", val dir: String = "IPTV Lecteur", val user: String = "", val pass: String = "") {
    val network get() = store == "smb" || store == "nfs"
    /** Partage choisi mais sans adresse : on enregistre sur l'appareil plutôt que d'échouer. */
    val remote get() = network && host.isNotBlank() && share.isNotBlank()

    fun save(p: SharedPreferences) = p.edit().putString("store", store).putString("host", host).putString("share", share).putString("dir", dir).putString("user", user).putString("pass", pass).apply()

    companion object {
        /** Change quand le stockage est réglé depuis le téléphone ou une sauvegarde, pour rafraîchir l'écran Réglages. */
        val rev = androidx.compose.runtime.mutableIntStateOf(0)
        fun load(ctx: Context): StoreCfg {
            val p = ctx.getSharedPreferences("storage", Context.MODE_PRIVATE)
            return StoreCfg(p.getString("store", "local")!!, p.getString("host", "")!!, p.getString("share", "")!!, p.getString("dir", "IPTV Lecteur")!!, p.getString("user", "")!!, p.getString("pass", "")!!)
        }
        fun prefs(ctx: Context) = ctx.getSharedPreferences("storage", Context.MODE_PRIVATE)
    }
}

interface Sink : Closeable { fun write(b: ByteArray, off: Int, len: Int) }

/** Accès à un partage SMB ou NFS. Les chemins sont relatifs au dossier choisi (« IPTV Lecteur »). */
class RemoteStore(private val c: StoreCfg) : Closeable {
    private var smbShare: DiskShare? = null
    private var smbClient: SMBClient? = null
    private var nfs: Nfs3? = null

    private fun rel(name: String) = (c.dir.trim('/', '\\').replace('\\', '/') + "/" + name).trim('/')

    private fun smb(): DiskShare {
        smbShare?.let { return it }
        val cl = SMBClient()
        val con = cl.connect(c.host.trim())
        val ses = con.authenticate(AuthenticationContext(c.user, c.pass.toCharArray(), ""))
        val sh = ses.connectShare(c.share.trim('/', '\\')) as DiskShare
        smbClient = cl; smbShare = sh
        return sh
    }

    private fun nfs3(): Nfs3 {
        nfs?.let { return it }
        // identifiant « uid:gid » dans le champ utilisateur (0:0 par défaut)
        val (uid, gid) = c.user.split(":").let { (it.getOrNull(0)?.toIntOrNull() ?: 0) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        val n = Nfs3(c.host.trim(), "/" + c.share.trim('/'), CredentialUnix(uid, gid, null), 3)
        nfs = n
        return n
    }

    private fun smbPath(p: String) = p.replace('/', '\\')

    fun mkdirs() {
        val d = rel("").trim('/')
        if (d.isEmpty()) return
        if (c.store == "smb") {
            val sh = smb(); var cur = ""
            for (part in d.split('/')) { cur = if (cur.isEmpty()) part else "$cur\\$part"; if (!sh.folderExists(cur)) sh.mkdir(cur) }
        } else {
            // le dossier existe souvent déjà : on ne le crée qu'au besoin, et un échec n'est fatal que s'il est toujours absent
            var cur = ""
            for (part in d.split('/')) {
                cur = "$cur/$part"
                val f = Nfs3File(nfs3(), cur)
                if (runCatching { f.exists() }.getOrDefault(false)) continue
                try { f.mkdir() } catch (e: Exception) { if (!runCatching { Nfs3File(nfs3(), cur).exists() }.getOrDefault(false)) throw e }
            }
        }
    }

    /** Taille du fichier, ou −1 s'il n'existe pas. */
    fun size(name: String): Long = if (c.store == "smb") {
        val p = smbPath(rel(name)); val sh = smb()
        if (sh.fileExists(p)) sh.getFileInformation(p).standardInformation.endOfFile else -1
    } else {
        val f = Nfs3File(nfs3(), "/" + rel(name))
        if (f.exists()) f.length() else -1
    }

    /** Écrit à partir de offset (0 = tout recommence). */
    fun writer(name: String, offset: Long): Sink = if (c.store == "smb") {
        val f = smb().openFile(smbPath(rel(name)), EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
            if (offset > 0) SMB2CreateDisposition.FILE_OPEN_IF else SMB2CreateDisposition.FILE_OVERWRITE_IF, null)
        var pos = offset
        val buf = java.io.ByteArrayOutputStream(1 shl 20)
        fun flush() { if (buf.size() > 0) { val a = buf.toByteArray(); f.write(a, pos, 0, a.size); pos += a.size; buf.reset() } }
        object : Sink {
            override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len); if (buf.size() >= (1 shl 20)) flush() }
            override fun close() { try { flush() } finally { f.close() } }
        }
    } else {
        val file = Nfs3File(nfs3(), "/" + rel(name))
        if (offset == 0L) { if (file.exists()) file.delete(); file.createNewFile() }
        val out = NfsFileOutputStream(file, offset, 0)
        object : Sink {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() = out.close()
        }
    }

    /** Flux de lecture séquentiel à partir de pos (un seul flux ouvert, réutilisé à chaque lecture). */
    fun reader(name: String, pos: Long): java.io.InputStream = if (c.store == "smb") {
        val f = smb().openFile(smbPath(rel(name)), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
        var p = pos
        object : java.io.InputStream() {
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int { val n = f.read(b, p, off, len); if (n > 0) p += n; return n }
            override fun close() = f.close()
        }
    } else {
        val ins = NfsFileInputStream(Nfs3File(nfs3(), "/" + rel(name)), pos, 256 * 1024)
        val tmp = ByteArray(64 * 1024)
        // la lecture de la bibliothèque échoue si on lui donne un décalage ou une taille arbitraires : on passe par un tampon fixe
        object : java.io.InputStream() {
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = ins.read(tmp, 0, minOf(len, tmp.size))
                if (n > 0) System.arraycopy(tmp, 0, b, off, n)
                return n
            }
            override fun close() = ins.close()
        }
    }

    fun read(name: String, pos: Long, buf: ByteArray, off: Int, len: Int): Int = reader(name, pos).use { it.read(buf, off, len) }

    fun delete(name: String) {
        if (c.store == "smb") { val p = smbPath(rel(name)); val sh = smb(); if (sh.fileExists(p)) sh.rm(p) }
        else { val f = Nfs3File(nfs3(), "/" + rel(name)); if (f.exists()) f.delete() }
    }

    /** Crée le dossier, écrit, relit et supprime un petit fichier. Renvoie un message. */
    fun test(): String {
        mkdirs()
        val name = ".iptv-lecteur-test"
        val data = "ok".toByteArray()
        writer(name, 0).use { it.write(data, 0, data.size) }
        val b = ByteArray(8)
        val n = read(name, 0, b, 0, b.size)
        delete(name)
        check(n == data.size) { "Relecture incorrecte" }
        return "Connexion réussie : écriture, lecture et suppression OK."
    }

    override fun close() {
        runCatching { smbShare?.close() }; runCatching { smbClient?.close() }
        smbShare = null; smbClient = null; nfs = null
    }
}
