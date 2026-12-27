package dev.alamo3.cabineq.player

import android.app.Application
import android.os.Looper
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import dev.alamo3.cabineq.FilePlayer
import dev.alamo3.cabineq.Settings
import dev.alamo3.cabineq.Track
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.time.Duration
import kotlin.random.Random

/**
 * The real player (FilePlayer + ExoEngine + Media3's ExoPlayer) on the JVM, with fake media in
 * place of Nebula/YouTube streams. The promise checked everywhere: what the app shows as playing
 * is what the player is playing, and "next" moves on.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerScenarioTest {
    private lateinit var app: Application
    private lateinit var fp: FilePlayer
    /** Titles that count as not ready (can't make sound yet). */
    private val notReady = HashSet<String>()

    private fun song(title: String) = Track(title = title, artist = "Test", source = Track.Source.ADDON, sourceId = "id-$title", durationMs = 200_000)

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FilePlayer.resetForTests()
        Settings(app).media3Player = true
        EngineTestHooks.buildPlayer = { ctx ->
            TestExoPlayerBuilder(ctx)
                .setLooper(Looper.getMainLooper())
                .setMediaSourceFactory(FakeMediaSourceFactory())
                .build()
        }
        EngineTestHooks.isReady = { t -> t.title !in notReady }
        EngineTestHooks.noLookAhead = true
        fp = FilePlayer.get(app)
    }

    @After fun tearDown() {
        runCatching { fp.stop() }
        pump(200)
        EngineTestHooks.buildPlayer = null
        EngineTestHooks.isReady = null
        EngineTestHooks.noLookAhead = false
        EngineTestHooks.lastPlayer = null
        FilePlayer.resetForTests()
    }

    // ---- helpers

    private val exo get() = EngineTestHooks.lastPlayer

    /** Runs the main looper (with simulated time) for [ms]. */
    private fun pump(ms: Long = 50) {
        val looper = shadowOf(Looper.getMainLooper())
        var left = ms
        while (left > 0) { looper.idleFor(Duration.ofMillis(10)); left -= 10 }
        Thread.sleep(2)
    }

    private fun until(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            pump(20)
            if (cond()) return
        }
        fail("timed out waiting for $what (screen: ${fp.currentTrack?.title}, player: ${playing()}, queue: ${titles()})")
    }

    private fun playing(): String? = exo?.currentMediaItem?.mediaMetadata?.title?.toString()
    private fun titles(): List<String> = fp.queue.map { it.title }

    /** The promise: the screen and the player agree, and the app's queue is the player's queue. */
    private fun assertInSync(context: String) {
        pump(100)
        val p = exo ?: fail("no player").let { return }
        assertEquals("$context: screen vs player", fp.currentTrack?.title, playing())
        val playerQueue = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaMetadata.title.toString() }
        assertEquals("$context: queue", titles(), playerQueue)
    }

    private fun start(vararg names: String) {
        fp.play(names.map(::song), 0, "test")
        until("the first song") { playing() == names[0] && exo?.mediaItemCount == names.size }
        fp.pause()
        assertInSync("start")
    }

    private fun next(): String? {
        val before = playing()
        fp.next()
        until("next to move on") { playing() != before }
        return playing()
    }

    // ---- scenarios

    @Test fun `next moves on, and screen follows`() {
        start("A", "B", "C")
        assertEquals("B", next()); assertInSync("after next")
        assertEquals("C", next()); assertInSync("after second next")
    }

    private fun recent() = dev.alamo3.cabineq.MediaBrowse.recentTracks(app).map { it.title }

    @Test fun `recently played has what was chosen and heard, not the queue or the radio's picks`() {
        // Chosen C is still marked from an earlier radio: playing it makes it the listener's.
        fp.play(listOf(song("A"), song("B"), song("C").copy(radio = true)), 0, "test")
        until("A in the history") { "A" in recent() }
        assertEquals("queued songs are not played songs", listOf("A"), recent())
        fp.skipTo(2)
        until("C in the history") { "C" in recent() }

        // The same queue resumed with a radio pick in it, as after a restart.
        fp.stop(); pump(200)
        FilePlayer.resetForTests()
        Settings(app).queueSnapshot = dev.alamo3.cabineq.QueueSnapshot("test", listOf(song("A"), song("R").copy(radio = true), song("D")), 1, 0)
        fp = FilePlayer.get(app)
        fp.play(fp.queue, 1, "test")
        until("the radio's pick") { playing() == "R" && fp.state == FilePlayer.State.PLAYING }
        pump(300)
        assertEquals("a radio pick stays out", false, "R" in recent())
        fp.skipTo(2)
        until("D in the history") { "D" in recent() }
        assertEquals("and stays out afterwards", false, "R" in recent())
    }

    /** v0.1.134: a reorder and the skip raced, the screen and the sound split, next got stuck. */
    @Test fun `an unready next song is played after a ready one, in sync`() {
        notReady += "B"
        start("A", "B", "C", "D")
        assertEquals("C plays first", "C", next())
        assertInSync("after the reorder")
        assertEquals(listOf("A", "C", "B", "D"), titles())
        notReady -= "B"                       // it got prepared meanwhile
        assertEquals("then B", "B", next())
        assertInSync("after B")
        assertEquals("D", next())
        assertInSync("after D")
    }

    /** A song that never gets ready is passed over a few times, never forever. */
    @Test fun `a never-ready song still gets its turn`() {
        notReady += "B"
        start("A", "B", "C", "D", "E", "F")
        val heard = mutableListOf<String?>()
        repeat(5) { heard += next(); assertInSync("step $it") }
        assert("B" in heard) { "B never played: $heard" }
    }

    @Test fun `nothing ready means no reorder`() {
        notReady += listOf("B", "C", "D")
        start("A", "B", "C", "D")
        assertEquals("B", next())
        assertEquals(listOf("A", "B", "C", "D"), titles())
        assertInSync("no reorder")
    }

    @Test fun `queue edits mid-play keep screen and player together`() {
        start("A", "B", "C", "D", "E")
        fp.enqueue(listOf(song("F"), song("G")))
        assertInSync("after enqueue")
        fp.playNext(song("X"))
        assertInSync("after play next")
        assertEquals("X", next())
        assertInSync("after next to X")
    }

    /** Many random edits and skips, readiness changing as it goes: always in sync. */
    @Test fun `random edits and skips never split screen and player`() {
        val rnd = Random(42)
        val names = (1..12).map { "S$it" }
        start(*names.toTypedArray())
        var extra = 0
        repeat(40) { step ->
            notReady.clear()
            fp.queue.forEach { if (rnd.nextInt(3) == 0) notReady += it.title }
            when (rnd.nextInt(5)) {
                0, 1 -> if (fp.currentIndex < fp.queue.lastIndex) next()
                2 -> fp.enqueue(listOf(song("E${extra++}")))
                3 -> fp.playNext(song("N${extra++}"))
                4 -> if (fp.currentIndex > 0) { fp.previous(); pump(300) }
            }
            assertInSync("step $step")
        }
    }
}
