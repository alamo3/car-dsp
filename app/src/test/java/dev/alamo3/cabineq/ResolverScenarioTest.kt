package dev.alamo3.cabineq

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.alamo3.cabineq.addon.AddonException
import dev.alamo3.cabineq.addon.AddonNotReady
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Where a song's audio comes from, with fake Nebula and YouTube whose answers and timing each test
 * decides: the situations that used to happen only on a drive (Nebula slow, TorBox still
 * downloading, YouTube slow, both failing) as tests that run in seconds.
 */
@RunWith(RobolectricTestRunner::class)
class ResolverScenarioTest {
    private lateinit var app: Application
    private val nebulaCalls = AtomicInteger()
    private val youtubeCalls = AtomicInteger()
    private var n = 0

    private fun song() = Track(title = "Song ${++n}", artist = "Test", source = Track.Source.ADDON, sourceId = "id-$n-${System.nanoTime()}")

    private fun nebula(delayMs: Long = 0, fail: (() -> Exception)? = null) {
        ResolverTestHooks.nebula = { t, _ ->
            nebulaCalls.incrementAndGet()
            Thread.sleep(delayMs)
            fail?.let { throw it() }
            TrackResolver.Resolved("https://nebula/${t.sourceId}", "FLAC", via = "TorBox")
        }
    }

    private fun youtube(delayMs: Long = 0, has: Boolean = true) {
        ResolverTestHooks.youtube = { t, _ ->
            youtubeCalls.incrementAndGet()
            Thread.sleep(delayMs)
            if (has) YouTubeCompanion.Link("https://youtube/${t.sourceId}", emptyMap(), "YouTube · OPUS", "vid") else null
        }
    }

    private fun resolve(t: Track, urgent: Boolean = true, waitIfPending: Boolean = false): TrackResolver.Resolved =
        TrackResolver.resolve(app, t, { }, { false }, 20_000L, waitIfPending = waitIfPending, urgent = urgent)

    private fun timed(block: () -> Unit): Long {
        val t0 = System.currentTimeMillis(); block(); return System.currentTimeMillis() - t0
    }

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ResolverTestHooks.reset()
    }

    @After fun tearDown() = ResolverTestHooks.reset()

    @Test fun `Nebula in time plays Nebula and YouTube is never asked`() {
        nebula(delayMs = 100); youtube()
        val r = resolve(song())
        assertEquals("TorBox", r.via)
        assertEquals(0, youtubeCalls.get())
    }

    @Test fun `slow Nebula loses to YouTube soon after the head start`() {
        nebula(delayMs = 8_000); youtube(delayMs = 200)
        var r: TrackResolver.Resolved? = null
        val ms = timed { r = resolve(song()) }
        assertEquals("YouTube", r!!.via)
        assertTrue("took $ms ms", ms < 4_000)
    }

    @Test fun `TorBox still downloading goes to YouTube at once`() {
        nebula(fail = { AddonNotReady(null, 30) }); youtube(delayMs = 100)
        var r: TrackResolver.Resolved? = null
        val ms = timed { r = resolve(song()) }
        assertEquals("YouTube", r!!.via)
        assertTrue("took $ms ms", ms < 1_500)
    }

    @Test fun `a song nobody has fails, and look-ahead stops asking`() {
        nebula(fail = { AddonException("no playable copy", 404) }); youtube(has = false)
        val t = song()
        runCatching { resolve(t) }.onSuccess { fail("should have failed") }
        val asked = nebulaCalls.get() + youtubeCalls.get()
        // Look-ahead right after: refused without asking either source again.
        runCatching { resolve(t, urgent = false) }.onSuccess { fail("should have failed") }
        assertEquals("look-ahead asked again", asked, nebulaCalls.get() + youtubeCalls.get())
        // The song itself, when it comes up, still tries.
        runCatching { resolve(t, urgent = true) }
        assertTrue(nebulaCalls.get() + youtubeCalls.get() > asked)
    }

    @Test fun `two asks for the same song share one lookup`() {
        nebula(fail = { AddonNotReady(null, 30) }); youtube(delayMs = 1_500)
        val t = song()
        val pool = Executors.newFixedThreadPool(2)
        val a = pool.submit<TrackResolver.Resolved> { resolve(t, urgent = false) }
        Thread.sleep(200)
        val b = pool.submit<TrackResolver.Resolved> { resolve(t, urgent = true) }
        assertEquals("YouTube", a.get(10, TimeUnit.SECONDS).via)
        assertEquals("YouTube", b.get(10, TimeUnit.SECONDS).via)
        assertEquals("YouTube lookups", 1, youtubeCalls.get())
        pool.shutdownNow()
    }

    @Test fun `a YouTube link fetched ahead makes the fallback instant`() {
        youtube(delayMs = 1_000)
        val t = song()
        assertTrue(TrackResolver.prefetchYouTube(app, t))
        assertEquals(1, youtubeCalls.get())
        nebula(fail = { AddonNotReady(null, 30) })
        var r: TrackResolver.Resolved? = null
        val ms = timed { r = resolve(t) }
        assertEquals("YouTube", r!!.via)
        assertEquals("no second lookup", 1, youtubeCalls.get())
        assertTrue("took $ms ms", ms < 500)
    }

    @Test fun `a YouTube link fetched ahead does not beat Nebula`() {
        youtube()
        val t = song()
        TrackResolver.prefetchYouTube(app, t)
        nebula(delayMs = 300)
        assertEquals("TorBox", resolve(t).via)
    }
}
