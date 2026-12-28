package com.iptvlecteur.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec

/** Source de données ExoPlayer qui lit un fichier d'un partage SMB/NFS (lecture à la position demandée). */
@UnstableApi
class RemoteDataSource(private val cfg: StoreCfg, private val name: String) : BaseDataSource(true) {
    private var store: RemoteStore? = null
    private var pos = 0L
    private var left = C.LENGTH_UNSET.toLong()
    private var uri: Uri? = null
    private var input: java.io.InputStream? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val s = RemoteStore(cfg).also { store = it }
        val size = s.size(name)
        if (size < 0) throw java.io.FileNotFoundException(name)
        pos = dataSpec.position
        left = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - pos
        input = s.reader(name, pos)
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val n = input!!.read(buffer, offset, minOf(length.toLong(), left).toInt())
        if (n <= 0) return C.RESULT_END_OF_INPUT
        pos += n; left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri() = uri
    override fun close() { runCatching { input?.close() }; input = null; store?.close(); store = null; uri = null; transferEnded() }
}
