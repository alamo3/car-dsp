package dev.alamo3.cabineq

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The radio with YouTube Music's song radio as its main source. */
@RunWith(RobolectricTestRunner::class)
class RadioStationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun song(title: String, artist: String, yt: String? = null) =
        Track(title = title, artist = artist, source = Track.Source.ADDON, durationMs = 200_000, youtubeId = yt)

    @After fun tearDown() { RadioTestHooks.station = null }

    @Test fun `picks come from the song's own radio, and a liked song becomes a new start`() {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        RadioTestHooks.station = { seed ->
            asked += seed.title
            (1..20).map { song("${seed.title} pick $it", "Zzq Artist ${seed.title} $it", "vid-${seed.title}-$it") }
        }
        val seed = song("Zzq Seed Song", "Zzq Seed Artist", "seed-id")
        val first = Radio.next(app, seed, exclude = Radio.identity(seed).toSet())
        assertNotNull(first)
        assertTrue("got ${first!!.title}", first.title.startsWith("Zzq Seed Song pick"))
        assertNotNull("playable from YouTube when Nebula isn't set up", first.youtubeId)
        assertTrue(Radio.reasonFor(first).orEmpty().contains("Zzq Seed Song"))

        // Already queued: never again.
        val second = Radio.next(app, seed, exclude = (Radio.identity(seed) + Radio.identity(first)).toSet())
        assertTrue(second != null && second.title != first.title)

        Radio.onSignal(app, Taste.Kind.LIKE, first, 1f)
        Radio.next(app, seed, exclude = (Radio.identity(seed) + Radio.identity(first)).toSet())
        assertTrue("asked for $asked", first.title in asked)
        assertEquals("each song's radio is fetched once", asked.distinct(), asked.toList())
    }
}
