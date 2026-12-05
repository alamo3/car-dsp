package dev.alamo3.cabineq

import kotlin.math.exp

/**
 * What the radio has learned in this listening session, kept apart from long-term taste.
 *
 * Long-term taste ([Taste]) says what you like. This says what you are in the mood for right now,
 * and forgets: a style skipped twice tonight is "not now", not "never", so its weight fades back
 * within the hour. Context and recent listening predict the next song far better than average
 * preference does (Spotify's CoSeRNN work found the same), and a skip is a noisy signal — people
 * skip songs they like when they are not in the mood for them.
 *
 * Three things live here:
 *  - **Anchors**: the artists the radio is built around. It starts on the seed and drifts: a song
 *    you play through or like can become a new anchor, so the radio wanders where you lead it
 *    instead of circling its first artist forever.
 *  - **Mood**: a decaying score per anchor, per artist and for exploration, moved by skips,
 *    play-throughs and likes.
 *  - **Exploration rate**: how often a pick deliberately comes from further out (artists similar
 *    to the similar ones). Set by the listener (Familiar / Balanced / Adventurous) and nudged by
 *    how exploratory picks are received — an explore-exploit balance in its simplest form.
 *
 * No Android here, so the rules are unit-tested.
 */
class RadioSession(seedArtist: String, private val now: () -> Long = System::currentTimeMillis) {

    /** A pick's origin, remembered so a reaction to it can be credited. */
    class Pick(val anchor: String?, val artist: String?, val explore: Boolean)

    private class Mood(var value: Float, var at: Long)

    /** Anchors, oldest first (display names). */
    private val anchorList = ArrayList<String>().apply { add(seedArtist) }
    private val moods = HashMap<String, Mood>()
    val seed: String = seedArtist

    @Synchronized fun anchors(): List<String> = anchorList.toList()

    /** The anchor whose neighbourhood was reached most recently: what exploration starts from. */
    @Synchronized fun newestAnchor(): String = anchorList.last()

    @Synchronized private fun mood(key: String): Float {
        val m = moods[key] ?: return 0f
        return m.value * exp(-(now() - m.at).toFloat() / MOOD_TAU_MS)
    }

    @Synchronized private fun nudge(key: String, by: Float) {
        val v = (mood(key) + by).coerceIn(-MOOD_CAP, MOOD_CAP)
        moods[key] = Mood(v, now())
    }

    fun anchorMood(anchor: String?): Float = anchor?.let { mood("a:" + it.lowercase()) } ?: 0f
    fun artistMood(artist: String?): Float = artist?.let { mood("r:" + it.lowercase()) } ?: 0f
    fun exploreMood(): Float = mood("x")

    /**
     * How often a pick should explore, given the listener's setting (0 familiar, 1 balanced,
     * 2 adventurous) and how recent explorations went.
     */
    fun exploreRate(level: Int): Float {
        val base = BASE_RATES[level.coerceIn(0, BASE_RATES.lastIndex)]
        return (base * exp(0.45f * exploreMood())).coerceIn(0.03f, 0.6f)
    }

    /** Session bonus for a candidate from [anchor] by [artist], added to its long-term score. */
    fun bonus(anchor: String?, artist: String?): Float =
        1.0f * anchorMood(anchor) + 0.8f * artistMood(artist)

    /**
     * A reaction to a song. [value] is the fraction played for a skip. [pick] is null for songs
     * the listener chose themselves; those still steer (a song you picked and played through is
     * the clearest "more of this" there is).
     *
     * @param drift a 0..1 draw; the song becomes an anchor when it is below the drift chance
     * @return the artist that became a new anchor, if any
     */
    @Synchronized
    fun onSignal(kind: Taste.Kind, value: Float, pick: Pick?, artist: String?, level: Int, drift: Float): String? {
        val anchor = pick?.anchor
        val explored = pick?.explore == true
        when (kind) {
            Taste.Kind.SKIP -> {
                val early = value < RadioRevision.EARLY_SKIP
                anchor?.let { nudge("a:" + it.lowercase(), if (early) -1.0f else -0.3f) }
                artist?.let { nudge("r:" + it.lowercase(), if (early) -1.5f else -0.4f) }
                if (explored) nudge("x", if (early) -1.0f else -0.3f)
            }
            Taste.Kind.DISLIKE -> {
                anchor?.let { nudge("a:" + it.lowercase(), -1.5f) }
                artist?.let { nudge("r:" + it.lowercase(), -3f) }
                if (explored) nudge("x", -1.5f)
            }
            Taste.Kind.COMPLETE, Taste.Kind.LIKE -> {
                val strength = if (kind == Taste.Kind.LIKE) 1.0f else 0.5f
                anchor?.let { nudge("a:" + it.lowercase(), strength) }
                artist?.let { nudge("r:" + it.lowercase(), strength) }
                if (explored) nudge("x", strength + 0.3f)
                val chance = if (kind == Taste.Kind.LIKE) 1f else DRIFT_CHANCE[level.coerceIn(0, DRIFT_CHANCE.lastIndex)]
                if (artist != null && drift < chance) return addAnchor(artist)
            }
            else -> {}
        }
        return null
    }

    /** Adds [artist] as the newest anchor; the least wanted one goes if there are too many. */
    private fun addAnchor(artist: String): String? {
        val existing = anchorList.indexOfFirst { it.equals(artist, ignoreCase = true) }
        if (existing >= 0) {
            // Already one: it becomes the newest (exploration starts from it).
            anchorList.add(anchorList.removeAt(existing))
            return null
        }
        anchorList.add(artist)
        if (anchorList.size > MAX_ANCHORS) {
            val drop = anchorList.dropLast(1).minByOrNull { anchorMood(it) }
            anchorList.remove(drop)
        }
        return artist
    }

    companion object {
        /** Session mood halves in about 20 minutes: "not now" wears off within the hour. */
        const val MOOD_TAU_MS = 30 * 60_000f
        const val MOOD_CAP = 4f
        const val MAX_ANCHORS = 3
        /** Familiar, balanced, adventurous: share of picks from further out. */
        val BASE_RATES = floatArrayOf(0.08f, 0.18f, 0.32f)
        /** Chance a played-through song becomes an anchor, by the same setting. */
        val DRIFT_CHANCE = floatArrayOf(0.15f, 0.3f, 0.5f)
    }
}
