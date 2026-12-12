package dev.alamo3.cabineq

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Nebula vs YouTube timing ([SourceRace]) and the radio's reaction to signals ([RadioRevision]). */
class SourceRaceTest {
    private val pool = Executors.newCachedThreadPool()
    private val race = SourceRace<String>(pool, headStartMs = 200, pollMs = 5)

    @After fun stop() { pool.shutdownNow() }

    private fun slow(ms: Long, value: String): () -> String = { Thread.sleep(ms); value }

    @Test fun `primary inside its head start wins and the secondary never starts`() {
        val asked = AtomicBoolean(false)
        val out = race.run(slow(20, "nebula"), { asked.set(true); "youtube" })
        assertTrue(out is SourceRace.Outcome.Primary && out.value == "nebula")
        assertTrue("YouTube asked although Nebula answered in time", !asked.get())
    }

    @Test fun `slow primary loses to the secondary`() {
        val start = System.currentTimeMillis()
        val out = race.run(slow(3_000, "nebula"), slow(50, "youtube"))
        assertTrue(out is SourceRace.Outcome.Secondary && out.value == "youtube")
        assertTrue("took too long", System.currentTimeMillis() - start < 1_500)
    }

    @Test fun `a failing primary starts the secondary at once`() {
        val start = System.currentTimeMillis()
        val out = race.run({ throw IllegalStateException("no source") }, slow(10, "youtube"))
        assertTrue(out is SourceRace.Outcome.Secondary)
        assertTrue("waited for the head start", System.currentTimeMillis() - start < 150)
    }

    @Test fun `both failing reports the primary's error`() {
        val err = IllegalStateException("TorBox caching")
        val out = race.run({ throw err }, { null })
        assertTrue(out is SourceRace.Outcome.PrimaryFailed && out.error === err)
    }

    @Test fun `secondary with nothing waits for a late primary`() {
        val out = race.run(slow(500, "nebula"), { null })
        assertTrue(out is SourceRace.Outcome.Primary && out.value == "nebula")
    }

    @Test fun `cancelling stops the race`() {
        val cancel = AtomicBoolean(false)
        pool.execute { Thread.sleep(100); cancel.set(true) }
        val thrown = runCatching { race.run(slow(5_000, "nebula"), slow(5_000, "youtube"), isCancelled = { cancel.get() }) }
            .exceptionOrNull()
        assertTrue(thrown is InterruptedException)
    }

    // ---------------- radio

    private val mine = listOf("a", "b")

    @Test fun `one early skip moves the artist back, a second drops them`() {
        assertTrue(RadioRevision.plan(Taste.Kind.SKIP, 0.1f, mine, 1) is RadioRevision.Action.MoveBack)
        val drop = RadioRevision.plan(Taste.Kind.SKIP, 0.1f, mine, 2)
        assertTrue(drop is RadioRevision.Action.Drop && drop.keys == mine)
    }

    @Test fun `a late skip changes nothing`() {
        assertTrue(RadioRevision.plan(Taste.Kind.SKIP, 0.6f, mine, 3) is RadioRevision.Action.None)
    }

    @Test fun `dislike drops, like and play-through bring the next one forward`() {
        assertTrue(RadioRevision.plan(Taste.Kind.DISLIKE, 0f, mine, 0) is RadioRevision.Action.Drop)
        val like = RadioRevision.plan(Taste.Kind.LIKE, 1f, mine, 0)
        assertTrue(like is RadioRevision.Action.BringForward && like.key == "a")
        assertTrue(RadioRevision.plan(Taste.Kind.COMPLETE, 1f, mine, 0) is RadioRevision.Action.BringForward)
    }

    @Test fun `nothing upcoming by the artist means nothing to do`() {
        assertTrue(RadioRevision.plan(Taste.Kind.DISLIKE, 0f, emptyList(), 0) is RadioRevision.Action.None)
    }

    @Test fun `early skips are forgotten after two hours`() {
        val t = 1_000_000_000L
        val one = RadioRevision.countSkip(null, t)
        assertEquals(2, RadioRevision.countSkip(one, t + 3_600_000L).first)
        assertEquals(1, RadioRevision.countSkip(one, t + RadioRevision.MEMORY_MS + 1).first)
    }
}

/** The radio's session memory: anchors that drift, mood that fades, exploration that adapts. */
class RadioSessionTest {
    private var clock = 1_000_000_000L
    private fun session() = RadioSession("Vicetone") { clock }
    private val explorePick = RadioSession.Pick("Vicetone", "Some Band", explore = true)

    @org.junit.Test fun `a liked song always becomes an anchor`() {
        val s = session()
        val added = s.onSignal(Taste.Kind.LIKE, 1f, null, "Lauv", level = 1, drift = 0.99f)
        org.junit.Assert.assertEquals("Lauv", added)
        org.junit.Assert.assertEquals(listOf("Vicetone", "Lauv"), s.anchors())
        org.junit.Assert.assertEquals("Lauv", s.newestAnchor())
    }

    @org.junit.Test fun `a played-through song drifts by chance, more when adventurous`() {
        val s = session()
        org.junit.Assert.assertNull(s.onSignal(Taste.Kind.COMPLETE, 1f, null, "Lauv", level = 0, drift = 0.4f))
        org.junit.Assert.assertEquals("Lauv", s.onSignal(Taste.Kind.COMPLETE, 1f, null, "Lauv", level = 2, drift = 0.4f))
    }

    @org.junit.Test fun `anchors are capped and the least wanted goes`() {
        val s = session()
        s.onSignal(Taste.Kind.SKIP, 0.1f, RadioSession.Pick("Vicetone", "X", false), "X", 1, 1f)  // Vicetone: not now
        listOf("A", "B", "C").forEach { s.onSignal(Taste.Kind.LIKE, 1f, null, it, 1, 0f) }
        org.junit.Assert.assertEquals(RadioSession.MAX_ANCHORS, s.anchors().size)
        org.junit.Assert.assertTrue("Vicetone" !in s.anchors())
    }

    @org.junit.Test fun `a skip lowers the anchor for now and fades within the hour`() {
        val s = session()
        val pick = RadioSession.Pick("Vicetone", "Some Band", explore = false)
        s.onSignal(Taste.Kind.SKIP, 0.1f, pick, "Some Band", 1, 1f)
        org.junit.Assert.assertTrue(s.bonus("Vicetone", "Some Band") < -2f)
        clock += 90 * 60_000L
        org.junit.Assert.assertTrue("still held against it after 90 min", s.bonus("Vicetone", "Some Band") > -0.3f)
    }

    @org.junit.Test fun `exploration adapts to how explorations go`() {
        val s = session()
        val base = s.exploreRate(1)
        s.onSignal(Taste.Kind.SKIP, 0.05f, explorePick, "Some Band", 1, 1f)
        s.onSignal(Taste.Kind.SKIP, 0.05f, explorePick, "Other Band", 1, 1f)
        org.junit.Assert.assertTrue(s.exploreRate(1) < base)
        val s2 = session()
        s2.onSignal(Taste.Kind.LIKE, 1f, explorePick, "Some Band", 1, 1f)
        org.junit.Assert.assertTrue(s2.exploreRate(1) > base)
        org.junit.Assert.assertTrue(session().exploreRate(2) > session().exploreRate(0))
    }
}

class RadioSessionSkipTest {
    private var clock = 2_000_000_000L
    private val familiar = RadioSession.Pick("Lipless", "Ross Quinn", explore = false)

    @org.junit.Test fun `skipping familiar picks raises exploration`() {
        val s = RadioSession("Lipless") { clock }
        val base = s.exploreRate(1)
        s.onSignal(Taste.Kind.SKIP, 0.05f, familiar, "Ross Quinn", 1, 1f)
        org.junit.Assert.assertTrue(s.exploreRate(1) > base)
    }

    @org.junit.Test fun `three early skips in a row ask for a jump, a play-through resets`() {
        val s = RadioSession("Lipless") { clock }
        repeat(2) { s.onSignal(Taste.Kind.SKIP, 0.05f, familiar, "Ross Quinn", 1, 1f) }
        org.junit.Assert.assertFalse(s.wantsJump())
        s.onSignal(Taste.Kind.SKIP, 0.05f, familiar, "Ross Quinn", 1, 1f)
        org.junit.Assert.assertTrue(s.wantsJump())
        s.onSignal(Taste.Kind.COMPLETE, 1f, familiar, "Ross Quinn", 1, 1f)
        org.junit.Assert.assertFalse(s.wantsJump())
    }

    @org.junit.Test fun `a jump leads and the skipped neighbourhood mostly goes`() {
        val s = RadioSession("Lipless") { clock }
        listOf("Praana", "Blonde Maze").forEach { s.onSignal(Taste.Kind.LIKE, 1f, null, it, 1, 0f) }
        s.jumpTo("Fred again..")
        org.junit.Assert.assertEquals("Fred again..", s.newestAnchor())
        org.junit.Assert.assertTrue(s.anchors().size <= 2)
    }

    @org.junit.Test fun `an anchor skipped twice is dropped, one is always kept`() {
        val s = RadioSession("Lipless") { clock }
        s.onSignal(Taste.Kind.LIKE, 1f, null, "Praana", 1, 0f)
        val p = RadioSession.Pick("Praana", "X", false)
        repeat(2) { s.onSignal(Taste.Kind.SKIP, 0.05f, p, "X", 1, 1f) }
        org.junit.Assert.assertTrue("Praana" !in s.anchors())
        val solo = RadioSession("Lipless") { clock }
        repeat(4) { solo.onSignal(Taste.Kind.SKIP, 0.05f, familiar, "Ross Quinn", 1, 1f) }
        org.junit.Assert.assertEquals(listOf("Lipless"), solo.anchors())
    }
}
