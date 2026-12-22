package dev.alamo3.cabineq.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Reads YouTube's streams a megabyte at a time; everything else passes straight through.
 *
 * YouTube's stream servers send a whole-file request at little more than playing speed and drop
 * long connections, but answer a bounded range at full speed (Sonora's player and yt-dlp both read
 * them this way). To Media3 it still looks like one request.
 *
 * A link can also stop working partway through a song. [renew] then gets one from another of
 * YouTube's apps, and reading goes on from the same byte, provided it is the very same file.
 */
@UnstableApi
class RangedDataSource(
    private val upstream: DataSource,
    private val renew: (dead: Uri) -> Fresh?,
    private val chunk: Long = CHUNK,
) : DataSource {
    /** Another link to the same song, with the request headers it needs. */
    class Fresh(val url: Uri, val headers: Map<String, String>)

    class Factory(private val upstream: DataSource.Factory, private val renew: (Uri) -> Fresh?) : DataSource.Factory {
        override fun createDataSource(): DataSource = RangedDataSource(upstream.createDataSource(), renew)
    }

    private var ranged = false
    private var spec: DataSpec? = null
    /** The next byte to hand out, and the one after the last wanted. */
    private var position = 0L
    private var end = 0L
    private var chunkLeft = 0L
    private var open = false
    private var renewals = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val total = size(dataSpec.uri)
        ranged = total > 0
        if (!ranged) return upstream.open(dataSpec)
        spec = dataSpec
        renewals = 0
        position = dataSpec.position
        end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) total else minOf(total, dataSpec.position + dataSpec.length)
        if (position < end) openChunk()
        return maxOf(0L, end - position)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!ranged) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        var empty = 0
        while (position < end) {
            if (!open) openChunk()
            val n = upstream.read(buffer, offset, minOf(length.toLong(), chunkLeft).toInt())
            if (n > 0) {
                position += n
                chunkLeft -= n
                if (chunkLeft == 0L) closeChunk()
                return n
            }
            // The server ended this piece early: ask again from here, but not for ever.
            closeChunk()
            if (++empty > 2) throw IOException("YouTube's server stopped sending at $position of $end")
        }
        return C.RESULT_END_OF_INPUT
    }

    private fun openChunk() {
        while (true) {
            val s = spec!!
            val length = minOf(chunk, end - position)
            try {
                upstream.open(s.buildUpon().setPosition(position).setLength(length).build())
                chunkLeft = length
                open = true
                return
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                runCatching { upstream.close() }
                if (e.responseCode !in REFUSED || renewals >= MAX_RENEWALS) throw e
                renewals++
                val fresh = renew(s.uri)?.takeIf { sameFile(it.url, s.uri) } ?: throw e
                spec = s.buildUpon().setUri(fresh.url).setHttpRequestHeaders(s.httpRequestHeaders + fresh.headers).build()
            }
        }
    }

    private fun closeChunk() {
        if (open) { open = false; upstream.close() }
    }

    override fun getUri(): Uri? = if (ranged) spec?.uri else upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        if (!ranged) { upstream.close(); return }
        spec = null
        ranged = false
        closeChunk()
    }

    companion object {
        const val CHUNK = 1024L * 1024
        private const val MAX_RENEWALS = 2
        private val REFUSED = setOf(401, 403, 410)

        fun isYouTube(uri: Uri): Boolean = uri.host?.endsWith(".googlevideo.com") == true

        /** A YouTube stream's length in bytes, which its link states; 0 for any other link. */
        private fun size(uri: Uri): Long =
            if (isYouTube(uri)) uri.getQueryParameter("clen")?.toLongOrNull() ?: 0L else 0L

        private fun sameFile(a: Uri, b: Uri): Boolean =
            size(a) == size(b) && a.getQueryParameter("itag") == b.getQueryParameter("itag")
    }
}
