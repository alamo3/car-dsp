package dev.alamo3.cabineq

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.alamo3.cabineq.music.SongKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Who a liked song counts for, and dropping artists from recommendations. */
@RunWith(RobolectricTestRunner::class)
class DropArtistTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private fun song(title: String, artist: String) = Track(title = title, artist = artist, source = Track.Source.ADDON)

    @Before @After fun clean() {
        Taste.blockedArtists(app).forEach { Taste.setArtistBlocked(app, it, false) }
        Taste.reset(app)
        RadioTestHooks.station = null
    }

    @Test fun `everyone credited is found, one act stays one act`() {
        assertEquals(listOf("Kaskade", "deadmau5", "Skylar Grey"), SongKey.credits("Move (feat. Skylar Grey)", "Kaskade, deadmau5"))
        assertEquals(listOf("Above & Beyond", "Zoë Johnston"), SongKey.credits("Good For Me", "Above & Beyond feat. Zoë Johnston"))
        assertEquals(listOf("Tyler, The Creator", "Kali Uchis"), SongKey.credits("See You Again (feat. Kali Uchis)", "Tyler, The Creator"))
        assertEquals(listOf("Kygo & Selena Gomez", "Kygo", "Selena Gomez"), SongKey.names("It Ain't Me", "Kygo & Selena Gomez"))
        assertEquals(listOf("Malcolm X"), SongKey.credits("Feature Film", "Malcolm X"))
    }

    @Test fun `a liked collaboration counts for the artist you listen to, not the one listed first`() {
        listOf("One", "Two", "Three").forEach { Taste.like(app, song(it, "Zz Favourite")) }
        val shared = song("Shared", "Zz Stranger, Zz Favourite")
        Taste.like(app, shared)
        val p = Taste.profile(app)
        assertEquals("Zz Favourite", p.lead(shared))
        assertEquals("Zz Favourite", p.topArtists(1).first().first)
        assertTrue("one song does not make a favourite", p.artistScore("Zz Stranger") < p.artistScore("Zz Favourite") / 4)
    }

    @Test fun `dropping an artist leaves the favourite's songs with them alone`() {
        listOf("One", "Two", "Three").forEach { Taste.like(app, song(it, "Zz Favourite")) }
        Taste.like(app, song("Shared", "Zz Stranger, Zz Favourite"))
        Taste.setArtistBlocked(app, "Zz Stranger", true)
        val p = Taste.profile(app)
        assertTrue(p.isBlocked(song("Solo", "Zz Stranger")))
        assertTrue("as a guest too", p.isBlocked(song("Other (feat. Zz Stranger)", "Zz Nobody")))
        assertFalse(p.isBlocked(song("New One", "Zz Stranger, Zz Favourite")))
        assertFalse(p.topArtists(20).any { it.first == "Zz Stranger" })
        assertEquals("Zz Favourite", p.lead(song("Shared", "Zz Stranger, Zz Favourite")))
        assertEquals(null, p.lead(song("Solo", "Zz Stranger")))
    }

    @Test fun `the home shelf leaves a dropped artist out`() {
        RadioTestHooks.station = { s -> (1..20).map { song("${s.title} pick $it", if (it % 2 == 0) "Zz Dropped" else "Zz Artist ${s.title} $it") } }
        listOf("A", "B", "C").forEach { Settings(app).recordPlayed(song("Zz Own $it", "Zz Mine $it")) }
        Taste.setArtistBlocked(app, "Zz Dropped", true)
        val shelf = Radio.recommend(app, 12)
        assertEquals(12, shelf.size)
        assertTrue(shelf.none { it.artist == "Zz Dropped" })
    }
}
