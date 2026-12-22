package dev.alamo3.cabineq.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** YouTube streams read in pieces, and a link dying mid-song. The "server" is a byte array. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class RangedDataSourceTest {
    private val file = ByteArray(1000) { (it % 251).toByte() }
    private val asked = ArrayList<Triple<String, Long, Long>>()

    /** Links from [app] serve only bytes before [diesAt]. */
    private inner class Server(val diesAt: Map<String, Long> = emptyMap()) : DataSource {
        var at = 0; var to = 0; var u: Uri? = null
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long {
            val app = dataSpec.uri.getQueryParameter("c").orEmpty()
            asked += Triple(app, dataSpec.position, dataSpec.length)
            if (dataSpec.position >= (diesAt[app] ?: Long.MAX_VALUE))
                throw HttpDataSource.InvalidResponseCodeException(403, null, null, emptyMap(), dataSpec, ByteArray(0))
            u = dataSpec.uri; at = dataSpec.position.toInt()
            to = if (dataSpec.length == C.LENGTH_UNSET.toLong()) file.size else at + dataSpec.length.toInt()
            return (to - at).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at >= to) return C.RESULT_END_OF_INPUT
            val n = minOf(length, to - at, 37)
            file.copyInto(buffer, offset, at, at + n); at += n
            return n
        }
        override fun getUri() = u
        override fun close() { u = null }
    }

    private fun yt(app: String, clen: Int = 1000, itag: Int = 251) =
        Uri.parse("https://rr1.googlevideo.com/videoplayback?c=$app&itag=$itag&clen=$clen")

    private fun readAll(s: DataSource, spec: DataSpec): ByteArray {
        s.open(spec)
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64)
        while (true) { val n = s.read(buf, 0, 64); if (n == C.RESULT_END_OF_INPUT) break; out.write(buf, 0, n) }
        s.close()
        return out.toByteArray()
    }

    @Test fun `a song is read whole, in pieces`() {
        val got = readAll(RangedDataSource(Server(), { null }, chunk = 300), DataSpec(yt("A")))
        assertArrayEquals(file, got)
        assertEquals(listOf(0L to 300L, 300L to 300L, 600L to 300L, 900L to 100L), asked.map { it.second to it.third })
    }

    @Test fun `starting partway (a seek) reads the rest`() {
        val got = readAll(RangedDataSource(Server(), { null }, chunk = 300), DataSpec.Builder().setUri(yt("A")).setPosition(450).build())
        assertArrayEquals(file.copyOfRange(450, 1000), got)
    }

    @Test fun `a link dying mid-song goes on from the same byte with another app's`() {
        val s = RangedDataSource(Server(mapOf("A" to 300L)), { RangedDataSource.Fresh(yt("B"), mapOf("User-Agent" to "b")) }, chunk = 300)
        assertArrayEquals(file, readAll(s, DataSpec(yt("A"))))
        assertEquals(listOf("A", "A", "B", "B", "B"), asked.map { it.first })
    }

    @Test fun `a different file is never spliced in`() {
        for (other in listOf(yt("B", clen = 999), yt("B", itag = 140))) {
            val s = RangedDataSource(Server(mapOf("A" to 300L)), { RangedDataSource.Fresh(other, emptyMap()) }, chunk = 300)
            val e = runCatching { readAll(s, DataSpec(yt("A"))) }.exceptionOrNull()
            assertTrue("$e", e is HttpDataSource.InvalidResponseCodeException)
        }
    }

    @Test fun `links that keep dying give up`() {
        val s = RangedDataSource(Server(mapOf("A" to 300L, "B" to 300L)), { RangedDataSource.Fresh(yt("B"), emptyMap()) }, chunk = 300)
        assertTrue(runCatching { readAll(s, DataSpec(yt("A"))) }.exceptionOrNull() is HttpDataSource.InvalidResponseCodeException)
    }

    @Test fun `other links pass straight through`() {
        val got = readAll(RangedDataSource(Server(), { null }, chunk = 300), DataSpec(Uri.parse("https://cdn.torbox.app/x?clen=1000")))
        assertArrayEquals(file, got)
        assertEquals(1, asked.size)
    }
}
