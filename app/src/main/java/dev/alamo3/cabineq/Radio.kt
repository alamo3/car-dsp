package dev.alamo3.cabineq

import android.content.Context
import android.os.SystemClock
import dev.alamo3.cabineq.addon.EclipseAddon
import dev.alamo3.cabineq.music.AddonMatch
import dev.alamo3.cabineq.music.Discover
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "Keep going from this song, one track at a time" — towards music you haven't heard.
 *
 * Candidates come from Deezer's public catalogue (fast, no key), fetched in parallel:
 *
 *  S. YouTube Music's own radio for the *song* (through the companion app), the main source when
 *     it is there: what people who play this song play next, not what is near its artist,
 *  A. the seed artist's top tracks — continuity with what is playing,
 *  C. the seed artist's Deezer radio and the top songs of similar artists,
 *  D. artists similar to your own favourites, so discovery follows your taste and not only the
 *     current song.
 *
 * Nebula is used for one thing only: finding the playable copy of a chosen song. That lookup is
 * the slow part (Nebula asks Tidal, which can take seconds or time out), so it is done ahead of
 * time: while a radio is on, [prepare] keeps the best-ranked candidates matched in the
 * background, a few a minute, and a pick takes an already-matched song without any request.
 * Pools for several artists, and every match, are kept on disk, so a restart starts warm.
 *
 * Ranking is discovery-first: a song you have never heard beats one you have, an artist you
 * have no history with gets a lift, anything played in the last three days is out, and familiar
 * songs sink the more you've heard them. Your taste still decides which new things come first:
 * artist affinity, likes, skips and dislikes all count. Songs from Deezer are only an index; each
 * pick is matched to the same recording on Nebula before it is queued.
 *
 * Exactly one track is returned at a time; [FilePlayer] chains calls to keep a deep queue.
 */
object Radio {
    private const val TAG = "CabinEQ/Radio"
    /** How long an artist's candidate pool is reused before it is fetched again. */
    private const val CACHE_TTL_MS = 6 * 3600_000L
    /** Artists whose pools are kept (in memory and on disk). */
    private const val POOLS_KEPT = 24      // a few anchors and their exploration rings
    /** Matched songs the background matcher keeps ready among the best-ranked candidates. */
    private const val READY_TARGET = 30
    /** A pick prefers a ready song among this many of the best-ranked ones. */
    private const val READY_WINDOW = 15
    /** Pause between background matches, and after Nebula fails to answer. */
    private const val MATCH_GAP_MS = 2_500L
    private const val MATCH_BACKOFF_MS = 30_000L
    /** Nebula's answer time for radio matching; past it the next candidate is tried. */
    private const val MATCH_TIMEOUT_MS = 12_000
    /** A song Nebula did not have is not looked for again for a week. */
    private const val UNMATCHED_TTL_MS = 7L * 24 * 3600_000
    /** A song played this recently is not offered again, liked or not. */
    private const val RECENT_MS = 3L * 24 * 3600 * 1000
    /** Nebula lookups per pick before giving up on discovered songs for this round. */
    private const val MAX_MATCH_TRIES = 4

    /** Discovered songs Nebula answered without (key -> when): not offered again for a while. */
    private val unmatched = ConcurrentHashMap<String, Long>()
    /** Discovered songs matched to Nebula (key -> the playable copy): picked without a request. */
    private val matched: MutableMap<String, Track> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Track>(256, 0.75f, false) {
            // Oldest matches go first once there are 2000: the newest are the useful ones.
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 2000
        })

    /** [anchor]: the artist whose neighbourhood it came from (set when a session pools them). */
    private class Candidate(val track: Track, val source: String, val anchor: String? = null, val bonus: Float = 0f)
    private class Pool(val artist: String, val at: Long, val candidates: List<Candidate>)

    /** Pools by artist (lowercase), least recently used first. Guarded by [buildLock]. */
    private val pools = object : LinkedHashMap<String, Pool>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pool>?) = size > POOLS_KEPT
    }

    /** Why each recent pick was made, by song: what the player shows under "Why this song". */
    private val reasons = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 60
    }

    /** Why the radio queued [t], or null when the listener chose it themselves. */
    fun reasonFor(t: Track): String? = synchronized(reasons) { Taste.keys(t).firstNotNullOfOrNull { reasons[it] } }

    // ---------------------------------------------------------------- session

    /** This listening session's anchors and mood; replaced when the radio starts on another artist. */
    @Volatile private var session: RadioSession? = null
    /** Where recent picks came from, by song, so a reaction to one can be credited. */
    private val picks = object : LinkedHashMap<String, RadioSession.Pick>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RadioSession.Pick>?) = size > 200
    }
    private val rnd = java.util.Random()
    /** Nebula lookups for an exploratory pick before settling for a familiar one. */
    private const val MAX_EXPLORE_TRIES = 2

    /** The song each anchor stands for (artist, lowercase): what YouTube Music's radio starts from. */
    private val anchorSongs = ConcurrentHashMap<String, Track>()

    private fun sessionFor(seedArtist: String, seed: Track? = null): RadioSession {
        session?.let { if (it.seed.equals(seedArtist, ignoreCase = true)) return it }
        DLog.i(TAG, "session: new, anchored on $seedArtist")
        anchorSongs.clear()
        if (seed != null && primaryArtist(seed.artist) != null) anchorSongs[seedArtist.lowercase()] = seed
        return RadioSession(seedArtist).also { session = it }
    }

    /** Every anchor's pool together, each candidate tagged with its anchor. */
    private fun sessionCandidates(context: Context, s: RadioSession): List<Candidate>? {
        val all = s.anchors().flatMap { a ->
            // First, so a song both sources know counts as YouTube Music's. Its order is its
            // judgement: the lift shrinks down the list.
            lifted(songPool(context, a), a) +
                (if (Taste.profile(context).isDropped(a)) emptyList() else poolFor(context, a).orEmpty()).map { Candidate(it.track, it.source, a) }
        }.distinctBy { key(it.track) }
        return all.ifEmpty { null }
    }

    private fun lifted(station: List<Candidate>, anchor: String): List<Candidate> =
        station.mapIndexed { i, c -> Candidate(c.track, c.source, anchor, STATION_LIFT * (1f - 0.6f * i / station.size)) }

    /** How much a song from YouTube Music's radio is preferred over Deezer's guesses. */
    private const val STATION_LIFT = 2.5f
    /** Songs whose radio could not be fetched (key -> when to ask again). */
    private val stationRetryAt = ConcurrentHashMap<String, Long>()
    private const val STATION_RETRY_MS = 3 * 60_000L

    /** YouTube Music's radio for the song [anchor] stands for; empty without a song or the companion. */
    private fun songPool(context: Context, anchor: String): List<Candidate> {
        val song = anchorSongs[anchor.lowercase()] ?: return emptyList()
        return stationOf(context, song, anchor)
    }

    private fun stationOf(context: Context, song: Track, anchor: String): List<Candidate> {
        loadCache(context)
        val k = "~song:" + key(song)
        // The picker, the matcher and a new anchor's warm-up can all want it at once: one request.
        return synchronized(stationLocks.getOrPut(k) { Any() }) { fetchSongPool(context, k, song, anchor) }
    }
    private val stationLocks = ConcurrentHashMap<String, Any>()

    private fun fetchSongPool(context: Context, k: String, song: Track, anchor: String): List<Candidate> {
        val now = SystemClock.elapsedRealtime()
        synchronized(buildLock) { pools[k]?.let { if (now - it.at < CACHE_TTL_MS) return it.candidates } }
        if (stationRetryAt[k]?.let { now < it } == true) return emptyList()
        val found = RadioTestHooks.station?.invoke(song)
            ?: if (YouTubeCompanion.hasRadio(context)) YouTubeCompanion.radio(context, song)?.map { it.toTrack() } else null
        val out = found.orEmpty().distinctBy { key(it) }.map { Candidate(it, "station", anchor) }
        if (out.isEmpty()) { stationRetryAt[k] = now + STATION_RETRY_MS; return emptyList() }
        synchronized(buildLock) { pools[k] = Pool(k, now, out) }
        DLog.i(TAG, "YouTube Music's radio for \"${song.title}\": ${out.size} songs in ${SystemClock.elapsedRealtime() - now} ms")
        return out
    }

    /**
     * A listener's reaction to a song while a radio is on: moves the session mood (a skip means
     * "not now", and fades), and may make the song's artist a new anchor so the radio follows.
     */
    fun onSignal(context: Context, kind: Taste.Kind, track: Track, value: Float) {
        val s = session ?: return
        val pick = synchronized(picks) { Taste.keys(track).firstNotNullOfOrNull { picks[it] } }
        val artist = lead(context, track)
        val level = Settings(context).radioAdventure
        val added = s.onSignal(kind, value, pick, artist, level, rnd.nextFloat())
        // The radio follows songs, not only artists: this is the one the new anchor stands for. A
        // liked song also takes over from an older one by the same artist.
        if (artist != null && (added != null || kind == Taste.Kind.LIKE)) anchorSongs[artist.lowercase()] = track
        if (pick?.explore == true || added != null) {
            DLog.i(TAG, "session: ${kind.name.lowercase()} on \"${track.title}\"" +
                (if (pick?.explore == true) " (an exploratory pick)" else "") +
                (added?.let { ", now also following $it" } ?: "") +
                ", explore rate ${"%.0f".format(s.exploreRate(level) * 100)}%, anchors ${s.anchors()}")
        }
        // Build the new neighbourhood ahead of the next pick.
        if (added != null) {
            val app = context.applicationContext
            builders.execute { runCatching { songPool(app, added) }; runCatching { poolFor(app, added) } }
        }
    }

    /** The session wants to leave its neighbourhood (a run of early skips). */
    fun wantsJump(): Boolean = session?.wantsJump() == true

    /**
     * Somewhere else entirely, after a run of skips: an artist the listener plays a lot who is not
     * part of the neighbourhood being skipped (not an anchor, not in its pools, not skipped
     * tonight). If their whole library is that one style, today's chart instead.
     */
    private fun jump(
        context: Context,
        s: RadioSession,
        neighbourhood: List<Candidate>,
        exclude: Set<String>,
        choose: (List<Candidate>, Int) -> Pair<Pair<Candidate, Float>, Track>?,
    ): Pair<Pair<Candidate, Float>, Track>? {
        val near = neighbourhood.mapNotNull { primaryArtist(it.track.artist)?.lowercase() }.toHashSet() +
            s.anchors().map { it.lowercase() }
        val away = Taste.profile(context).topArtists(30)
            .mapNotNull { primaryArtist(it.first) }
            .filter { it.lowercase() !in near && s.artistMood(it) >= 0f }
            .take(12)
            .shuffled(rnd)
        for (a in away.take(3)) {
            val pool = poolFor(context, a)?.map { Candidate(it.track, it.source, a) } ?: continue
            val got = choose(pool, MAX_EXPLORE_TRIES) ?: continue
            s.jumpTo(a)
            anchorSongs[a.lowercase()] = got.second
            DLog.i(TAG, "session: ${RadioSession.JUMP_AFTER_SKIPS}+ skips in a row, jumping to $a; anchors ${s.anchors()}")
            return got
        }
        val chart = runCatching { Discover.chart() }.getOrDefault(emptyList())
            .filter { t -> primaryArtist(t.artist)?.lowercase() !in near && identity(t).none { it in exclude } }
            .map { Candidate(it, "explore", primaryArtist(it.artist)) }
        val got = if (chart.isEmpty()) null else choose(chart.shuffled(rnd), MAX_EXPLORE_TRIES)
        if (got != null) {
            DLog.i(TAG, "session: skips in a row and no favourites outside this style; trying the chart")
            // The chart song's artist leads if it lands: the session follows from there.
            got.first.first.anchor?.let { s.jumpTo(it); anchorSongs[it.lowercase()] = got.second }
        } else {
            // Don't try again on every pick (each try is several lookups): after the next skips.
            s.clearStreak()
            DLog.i(TAG, "session: wanted to jump, found nothing playable elsewhere")
        }
        return got
    }

    /**
     * Further out from [artist]: artists similar to its similar artists, minus the first ring.
     * Deezer's "similar" stays inside one style; two steps out is where the radio finds a
     * neighbouring one. Cached like a pool.
     */
    private fun explorePool(context: Context, artist: String): List<Candidate>? {
        loadCache(context)
        val k = "~explore:" + artist.lowercase()
        synchronized(buildLock) {
            pools[k]?.let { if (SystemClock.elapsedRealtime() - it.at < CACHE_TTL_MS) return it.candidates }
        }
        val started = SystemClock.elapsedRealtime()
        val id = runCatching { Discover.artistId(artist) }.getOrNull() ?: return null
        val first = runCatching { Discover.related(id, 12) }.getOrDefault(emptyList())
        if (first.isEmpty()) return null
        val ring1 = first.map { it.name.lowercase() }.toSet() + artist.lowercase()
        val hops = first.shuffled(rnd).take(4).map { a ->
            builders.submit(Callable { runCatching { Discover.related(a.id, 8) }.getOrDefault(emptyList()) })
        }
        val ring2 = hops.flatMap { f -> runCatching { f.get(15, TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
            .filter { it.name.lowercase() !in ring1 && Taste.profile(context).artistScore(it.name) > -3f }
            .distinctBy { it.id }
            .shuffled(rnd)
            .take(8)
        val out = runCatching { Discover.topOf(ring2, 2) }.getOrDefault(emptyList())
            .map { Candidate(it, "explore", artist) }
            .distinctBy { key(it.track) }
        if (out.isEmpty()) return null
        synchronized(buildLock) { pools[k] = Pool(k, started, out) }
        DLog.i(TAG, "explore pool around $artist: ${out.size} songs from ${ring2.map { it.name }}")
        return out
    }

    /** Why the last pick was made, shown in settings so the engine is never a black box. */
    @Volatile var lastReason: String? = null
        private set

    /** One recording = one entry (same identity the taste engine uses). */
    fun key(t: Track): String = Taste.key(t)

    /**
     * Every identity this track can be known by. The addon does not attach an ISRC to artist
     * top-tracks but does to search results, and Deezer never does, so the same song can arrive
     * with only one of the two; exclusion has to match on either.
     */
    fun identity(t: Track): List<String> = Taste.keys(t)

    /**
     * The best next track for this session, or null when the pool is exhausted. Blocking (a
     * handful of addon calls, cached per seed artist for 10 minutes), so call it off the audio
     * thread.
     *
     * @param sessionArtists artists heard in the last few tracks ("what is playing now")
     * @param currentArtist  the artist of the track that just started, so we don't chain albums
     */
    fun next(
        context: Context,
        seed: Track,
        exclude: Set<String>,
        sessionArtists: Set<String> = emptySet(),
        currentArtist: String? = null,
    ): Track? {
        // A queue with no artist anywhere (untagged files) goes by what this phone plays most.
        val artist = lead(context, seed)
            ?: Taste.profile(context).topArtists(1).firstOrNull()?.let { primaryArtist(it.first) }
            ?: run {
                DLog.i(TAG, "next: no artist to go on (seed \"${seed.title}\")")
                return null
            }
        val session = sessionFor(artist, seed)
        youtubeOk = RadioTestHooks.station != null || YouTubeCompanion.usable(context)
        youtubeAlone = Settings(context).addonLink.isBlank()
        val level = Settings(context).radioAdventure
        val candidates = sessionCandidates(context, session) ?: poolFor(context, artist) ?: run {
            DLog.i(TAG, "next: no related songs for $artist")
            return null
        }
        val ranked = rank(context, candidates, exclude, sessionArtists, currentArtist, artist, session)
        DLog.i(TAG, "next: $artist (anchors ${session.anchors()}), ${candidates.size} related, ${ranked.size} left after excluding ${exclude.size} queued")
        // Keep the background matcher on this artist: it is what makes the next pick instant.
        prepare(context, seed)
        val link = Settings(context).addonLink

        /** The best of [list] that is playable: a ready copy among the top few, else live matches. */
        fun choose(list: List<Pair<Candidate, Float>>, maxTries: Int): Pair<Pair<Candidate, Float>, Track>? {
            // 1. A song already matched (in the background, or earlier) among the best few: no
            //    request at all. Slightly lower-ranked but ready beats best-ranked but unknown.
            for (c in list.take(READY_WINDOW)) {
                val ready = readyCopy(c.first.track) ?: continue
                return c to ready
            }
            // 2. Nothing ready yet (a radio just started): match live, the best few, with a short
            //    timeout. Only a real miss writes a song off; a timeout just moves on.
            var tries = 0
            for (c in list) {
                readyCopy(c.first.track)?.let { return c to it }
                if (link.isBlank() || tries >= maxTries) break
                val k = key(c.first.track)
                if (isUnmatched(k)) continue
                tries++
                when (val r = AddonMatch.match(EclipseAddon(link, MATCH_TIMEOUT_MS), c.first.track)) {
                    is AddonMatch.Outcome.Found -> {
                        val copy = remember(c.first.track, r.track)
                        // Matched to a song that is already queued under another name: not again.
                        if (identity(copy).none { it in exclude }) return c to copy
                    }
                    AddonMatch.Outcome.NotFound -> {
                        unmatched[k] = System.currentTimeMillis()
                        DLog.i(TAG, "not on Nebula: ${c.first.track.title} (${c.first.track.artist})")
                        readyCopy(c.first.track)?.let { return c to it }      // YouTube has it
                    }
                    is AddonMatch.Outcome.Failed ->
                        DLog.i(TAG, "Nebula did not answer for ${c.first.track.title}: ${r.error.javaClass.simpleName}")
                }
            }
            DLog.i(TAG, "next: none of the top picks are on Nebula ($tries tried)")
            return null
        }

        // Skipped several in a row: the whole neighbourhood is wrong for now. Leave it for one of
        // the listener's other favourites — reshuffling inside it is what kept the radio stuck.
        val jumped = if (session.wantsJump()) {
            jump(context, session, candidates, exclude) { list, tries ->
                choose(rank(context, list, exclude, sessionArtists, currentArtist, artist, session), tries)
            }
        } else null
        // Now and then, a step further out (more often when exploring has been going well).
        val rate = session.exploreRate(level)
        // Newest anchor first; if its ring is used up (all queued or not on Nebula), the next.
        val explored = if (jumped == null && rnd.nextFloat() < rate) {
            session.anchors().asReversed().take(2).firstNotNullOfOrNull { a ->
                explorePool(context, a)?.let { out ->
                    choose(rank(context, out, exclude, sessionArtists, currentArtist, artist, session), MAX_EXPLORE_TRIES)
                }
            }.also { if (it == null) DLog.i(TAG, "explore: nothing playable further out, a familiar pick instead") }
        } else null
        val chosen = jumped ?: explored ?: choose(ranked, MAX_MATCH_TRIES) ?: return null
        val best = chosen.first
        val track: Track? = chosen.second
        val t = track ?: return null
        val profile = Taste.profile(context)
        val currentKey = primaryArtist(currentArtist)?.lowercase()
        val anchor = best.first.anchor ?: artist
        val source = when (best.first.source) {
            "artist" -> if (primaryArtist(t.artist)?.lowercase() == currentKey) "same artist" else "more from ${t.artist}"
            "scene" -> "another artist from the same playlists"
            "similar" -> "similar to $anchor"
            "station" -> "goes with ${anchorSongs[anchor.lowercase()]?.title?.let { "“$it”" } ?: anchor}"
            "explore" -> "a step further out from $anchor"
            else -> "similar to artists you play"
        }
        synchronized(picks) {
            picks[key(t)] = RadioSession.Pick(anchor, primaryArtist(t.artist), best.first.source == "explore")
        }
        val why = "$source · ${profile.why(best.first.track, sessionArtists)}"
        lastReason = "${t.title} — $why"
        synchronized(reasons) { reasons[key(t)] = why }
        DLog.i(TAG, "pick: ${t.title} (${t.artist}) score=${"%.2f".format(best.second)} [$source]")
        return t
    }

    /**
     * The songs the home shelf starts from: the last one chosen, one lately liked or chosen, and
     * one out of the listener's playlists. The last two change every few hours, so the shelf does too, while the
     * radios they lead to stay cached in between.
     */
    private fun shelfSeeds(context: Context): List<Track> {
        val history = Settings(context).playHistory()
        val turn = java.util.Random(System.currentTimeMillis() / CACHE_TTL_MS)
        val lately = (Library.liked(context).take(25) + history.take(15)).distinctBy { key(it) }.shuffled(turn).take(10)
        val listed = Library.playlists(context).flatMap { it.tracks }.shuffled(turn).take(10)
        val some = (0 until 10).flatMap { listOfNotNull(lately.getOrNull(it), listed.getOrNull(it)) }
        return (history.take(1) + some)
            .filter { lead(context, it) != null }
            .distinctBy { lead(context, it)!!.lowercase() }
            .take(SHELF_SEEDS)
    }
    private const val SHELF_SEEDS = 3

    /** YouTube Music's radio for each of [seeds], fetched side by side; the anchor is the song. */
    private fun shelfStations(context: Context, seeds: List<Track>): List<Candidate> =
        seeds.map { s -> s to builders.submit<List<Candidate>> { stationOf(context, s, key(s)) } }
            .flatMap { (s, f) -> lifted(runCatching { f.get(20, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList()), key(s)) }
            .distinctBy { key(it.track) }

    /**
     * Song-level recommendations for a home shelf: YouTube Music's radio for a few of the
     * listener's own songs, in the same ranking as [next], taken in turn from each and spaced so
     * one artist cannot fill the row. Deezer's neighbours of one artist only fill what is missing. Blocking like [next] — call it off the main thread.
     */
    fun recommend(context: Context, count: Int = 12): List<Track> {
        val app = context.applicationContext
        val stations = shelfStations(app, shelfSeeds(app))
        val out = LinkedHashMap<String, Track>()
        if (stations.isNotEmpty()) shelf(app, stations, null, count).forEach { out.putIfAbsent(key(it), it) }
        val fromStations = out.size
        if (out.size < count) neighbours(app, count).forEach { if (out.size < count) out.putIfAbsent(key(it), it) }
        DLog.i(TAG, "recommend: $fromStations from YouTube Music's radios, ${out.size - fromStations} from Deezer")
        return out.values.toList()
    }

    /** The shelf without YouTube Music: what is near the artist of the moment. */
    private fun neighbours(context: Context, count: Int): List<Track> {
        val seedArtist = Settings(context).radioSeed?.let { lead(context, it) }
            ?: Taste.profile(context).topArtists(1).firstOrNull()?.let { primaryArtist(it.first) }
            ?: run {
                DLog.i(TAG, "recommend: no seed yet")
                return emptyList()
            }
        // The radio's own songs when it is on; a home page that opens cold uses Deezer's.
        val candidates = session?.takeIf { it.seed.equals(seedArtist, ignoreCase = true) }?.let { sessionCandidates(context, it) }
            ?: poolFor(context, seedArtist) ?: run {
            DLog.i(TAG, "recommend: no pool for $seedArtist")
            return emptyList()
        }
        return shelf(context, candidates, seedArtist, count)
    }

    private fun shelf(context: Context, candidates: List<Candidate>, seedArtist: String?, count: Int): List<Track> {
        // The player may not exist yet when the home page renders; the snapshot is the same queue.
        val queue = FilePlayer.peek()?.queue?.takeIf { it.isNotEmpty() }
            ?: Settings(context).queueSnapshot?.tracks.orEmpty()
        val exclude = queue.flatMap { identity(it) }.toHashSet()
        val session = queue.takeLast(5).mapNotNull { it.artist }.toSet()
        val byRank = rank(context, candidates, exclude, session, queue.lastOrNull()?.artist, seedArtist)
        // In turn from each starting song, best first, so one of them cannot take the whole row.
        val lanes = byRank.groupBy { it.first.anchor }.values.toList()
        val ranked = (0 until (lanes.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lanes.mapNotNull { it.getOrNull(i) } }
        // A song Nebula lacks can still be offered when YouTube has it.
        val youtube = RadioTestHooks.station != null || YouTubeCompanion.usable(context)
        DLog.i(TAG, "recommend: ${queue.size} queued, ${ranked.size} ranked, first=${ranked.firstOrNull()?.first?.track?.title}")
        // One song per artist first (a discovery shelf should be a spread), then a second each
        // if the pool is thin. Discovered songs are matched to Nebula when tapped.
        val out = ArrayList<Track>(count)
        val perArtist = HashMap<String, Int>()
        val shown = HashSet<String>()
        for (cap in 1..2) {
            for ((candidate, _) in ranked) {
                if (out.size >= count) break
                if (key(candidate.track) in shown) continue
                val onlyYouTube = isUnmatched(key(candidate.track))
                if (onlyYouTube && (candidate.track.youtubeId == null || !youtube)) continue
                val a = primaryArtist(candidate.track.artist)?.lowercase().orEmpty()
                if ((perArtist[a] ?: 0) >= cap) continue
                perArtist[a] = (perArtist[a] ?: 0) + 1
                shown += key(candidate.track)
                // Without its YouTube video, so that a tap still tries Nebula's copy first.
                out += if (onlyYouTube) candidate.track else candidate.track.copy(youtubeId = null)
            }
        }
        return out
    }

    /** The scoring rules, shared by the one-ahead pick and the shelf. */
    private fun rank(
        context: Context,
        candidates: List<Candidate>,
        exclude: Set<String>,
        sessionArtists: Set<String>,
        currentArtist: String?,
        seedArtist: String?,
        session: RadioSession? = null,
    ): List<Pair<Candidate, Float>> {
        val profile = Taste.profile(context)
        val now = System.currentTimeMillis()
        val current = primaryArtist(currentArtist)?.lowercase()
        val sessionKeys = sessionArtists.mapNotNull { primaryArtist(it)?.lowercase() }.toSet()
        val seedKey = primaryArtist(seedArtist)?.lowercase()
        // How many of the last few picks were the seed artist? Used to break out of a streak.
        val seedRun = sessionKeys.count { it == seedKey }
        val jitter = java.util.Random()
        return candidates
            // Excluded by what will actually be queued too: a Deezer entry and its Nebula copy can
            // carry different keys (an ISRC, "feat." in the title or artist), and checking only the
            // Deezer one let the same matched song be queued again and again.
            .filter { c -> (identity(c.track) + readyIdentity(c.track)).none { it in exclude } }
            .filter { !profile.isDisliked(it.track) && !profile.skippedRecently(it.track) }
            // Played in the last three days: not again yet, however much you like it.
            .filter { now - profile.lastPlayedAt(it.track) > RECENT_MS }
            .map { candidate ->
                val t = candidate.track
                val a = primaryArtist(t.artist)?.lowercase()
                // Taste fit: how much you like this artist and what you've told us about the
                // song. Capped, so a favourite artist can't drown out everything new.
                var score = (profile.artistScore(t.artist) * 0.6f).coerceIn(-4f, 3f)
                val affinity = profile.trackAffinity(t)
                if (affinity < 0f) score += affinity            // skips count in full
                // Novelty: the point of the radio. Unheard beats heard; heard sinks with use.
                val heard = profile.heardCount(t)
                score += if (heard == 0) 3f else -1.5f - 0.3f * heard.coerceAtMost(5)
                if (profile.isLiked(t)) score += 1.5f              // a liked song may come back, rarely
                if (!profile.knowsArtist(t.artist)) score += 1.5f  // an artist you've never played
                score += when (candidate.source) {
                    "similar", "taste" -> 1.0f
                    "scene" -> 0.6f
                    "station" -> candidate.bonus
                    else -> 0f
                }
                // Continuity: the same artist is a small plus, but never a lock-in.
                if (a != null && a in sessionKeys) score += 0.5f
                if (a != null && a == current) score -= 1.5f
                // Monotony: the more this artist already appears, the less we want another one.
                if (a != null) score -= 1.0f * sessionKeys.count { it == a }
                // Break out of an artist streak.
                if (a != null && a != seedKey && seedRun >= 2) score += 1.2f
                // This session's mood: what was skipped tonight sinks for a while, what was
                // played through rises. It fades, so "not now" never becomes "never".
                if (session != null) score += session.bonus(candidate.anchor, primaryArtist(t.artist))
                // A little shuffle so the same seed doesn't give the same order every time.
                score += jitter.nextFloat() * 0.6f
                candidate to score
            }
            .sortedByDescending { it.second }
    }

    /**
     * Builds the pool ahead of time (called when a car session starts), so the first "For you"
     * render does not spend a few seconds on a dozen addon calls.
     */
    fun warm(context: Context) {
        val seedArtist = Settings(context).radioSeed?.let { lead(context, it) }
            ?: Taste.profile(context).topArtists(1).firstOrNull()?.let { primaryArtist(it.first) }
            ?: return
        runCatching { poolFor(context, seedArtist) }
    }

    // ---------------------------------------------------------------- ready songs

    private fun isUnmatched(k: String): Boolean {
        val at = unmatched[k] ?: return false
        if (System.currentTimeMillis() - at < UNMATCHED_TTL_MS) return true
        unmatched.remove(k)
        return false
    }

    private fun readyIdentity(t: Track): List<String> = matched[key(t)]?.let { identity(it) }.orEmpty()

    /** The playable copy of [t] if there is one without a request: its own, or a match. */
    private fun readyCopy(t: Track): Track? {
        if (t.sourceId != null || t.streamUrl != null) return t
        matched[key(t)]?.let { return it }
        // Nebula was asked and has no copy, but this came from YouTube Music, so it plays from there.
        return if (t.youtubeId != null && youtubeOk && (youtubeAlone || isUnmatched(key(t)))) t else null
    }
    @Volatile private var youtubeOk = false
    /** No Nebula link is set: YouTube is the only source. */
    @Volatile private var youtubeAlone = false

    /**
     * A matched copy that turned out unplayable (Nebula 404s it, or has no copy): forget the match
     * and write the song off like any other miss, so the radio stops queuing a song that fails.
     */
    fun forgetMatch(copy: Track) {
        val id = copy.sourceId ?: return
        val gone = synchronized(matched) { matched.entries.filter { it.value.sourceId == id }.map { it.key } }
        if (gone.isEmpty()) return
        val now = System.currentTimeMillis()
        gone.forEach { matched.remove(it); unmatched[it] = now }
        DLog.i(TAG, "forgot the Nebula match for \"${copy.title}\": it no longer plays")
    }

    /** Stores a match; the addon's copy plays, the discovered cover is kept if it has none. */
    private fun remember(discovered: Track, found: EclipseAddon.Track): Track {
        val resolved = found.toTrack()
        val copy = resolved.copy(artworkUrl = resolved.artworkUrl ?: discovered.artworkUrl)
        matched[key(discovered)] = copy
        return copy
    }

    @Volatile private var preparing: String? = null
    @Volatile private var matcherRunning = false
    private val matcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CabinEQ-RadioPrep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /**
     * Gets the radio for [seed] ready in the background: the pool built (in parallel, from
     * Deezer) and the best-ranked candidates matched on Nebula, a few a minute, until
     * [READY_TARGET] are ready. Returns at once; safe to call as often as wanted. Stops by itself
     * when the radio is off.
     */
    fun prepare(context: Context, seed: Track?) {
        val artist = lead(context, seed)
            ?: Taste.profile(context).topArtists(1).firstOrNull()?.let { primaryArtist(it.first) }
            ?: return
        preparing = artist
        if (matcherRunning) return
        matcherRunning = true
        val app = context.applicationContext
        matcher.execute {
            try { runMatcher(app) } catch (e: Exception) {
                DLog.w(TAG, "background matching stopped", e)
            } finally { matcherRunning = false }
        }
    }

    private fun runMatcher(context: Context) {
        loadCache(context)
        var sinceSave = 0
        while (true) {
            val artist = preparing ?: break
            // Only while a radio is on: nothing is fetched for a queue that will just end.
            if (FilePlayer.peek()?.radioActive != true) break
            val link = Settings(context).addonLink.takeIf { it.isNotBlank() } ?: break
            val s = session?.takeIf { it.seed.equals(artist, ignoreCase = true) }
            val pool = s?.let { sessionCandidates(context, it) } ?: poolFor(context, artist) ?: break
            val queue = FilePlayer.peek()?.queue.orEmpty()
            val exclude = queue.flatMap { identity(it) }.toHashSet()
            val top = rank(context, pool, exclude, emptySet(), null, artist, s)
                .take(READY_TARGET + READY_WINDOW).map { it.first.track }
            val ready = top.count { readyCopy(it) != null }
            val next = top.firstOrNull { readyCopy(it) == null && !isUnmatched(key(it)) }
            if (ready >= READY_TARGET || next == null) {
                if (sinceSave > 0) { saveCache(context); sinceSave = 0 }
                Thread.sleep(MATCH_BACKOFF_MS)        // enough ready: look again as the queue moves
                continue
            }
            when (val r = AddonMatch.match(EclipseAddon(link, MATCH_TIMEOUT_MS), next)) {
                is AddonMatch.Outcome.Found -> { remember(next, r.track); sinceSave++ }
                AddonMatch.Outcome.NotFound -> { unmatched[key(next)] = System.currentTimeMillis(); sinceSave++ }
                is AddonMatch.Outcome.Failed -> {
                    // Nebula is struggling: back off rather than add to its load.
                    DLog.i(TAG, "background match: Nebula did not answer (${r.error.javaClass.simpleName}); pausing")
                    Thread.sleep(MATCH_BACKOFF_MS)
                    continue
                }
            }
            if (sinceSave >= 5) { saveCache(context); sinceSave = 0 }
            Thread.sleep(MATCH_GAP_MS)
        }
        saveCache(context)
    }

    // ---------------------------------------------------------------- disk cache

    @Volatile private var loaded = false

    private fun cacheFile(context: Context) = File(context.filesDir, "radio-cache.json")

    private fun loadCache(context: Context) {
        if (loaded) return
        synchronized(buildLock) {
            if (loaded) return
            loaded = true
            runCatching {
                val o = JSONObject(cacheFile(context).readText())
                val now = System.currentTimeMillis()
                o.optJSONArray("pools")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        // Wall-clock age on disk, converted to this boot's clock for the TTL check.
                        val age = now - p.optLong("savedAt")
                        if (age !in 0 until CACHE_TTL_MS) continue
                        val cands = p.optJSONArray("candidates") ?: continue
                        val list = (0 until cands.length()).mapNotNull { j ->
                            val c = cands.optJSONObject(j) ?: return@mapNotNull null
                            val t = c.optJSONObject("track")?.let(Track::fromJson) ?: return@mapNotNull null
                            Candidate(t, c.optString("source", "similar"))
                        }
                        val artist = p.optString("artist")
                        if (list.isNotEmpty() && artist.isNotBlank()) {
                            pools[artist.lowercase()] = Pool(artist, SystemClock.elapsedRealtime() - age, list)
                        }
                    }
                }
                o.optJSONObject("matched")?.let { m ->
                    m.keys().forEach { k -> m.optJSONObject(k)?.let(Track::fromJson)?.let { matched[k] = it } }
                }
                o.optJSONObject("unmatched")?.let { u ->
                    u.keys().forEach { k -> val at = u.optLong(k); if (now - at < UNMATCHED_TTL_MS) unmatched[k] = at }
                }
                DLog.i(TAG, "cache: ${pools.size} pools, ${matched.size} matched, ${unmatched.size} not on Nebula")
            }
        }
    }

    private fun saveCache(context: Context) {
        runCatching {
            val now = System.currentTimeMillis()
            val clock = SystemClock.elapsedRealtime()
            val o = JSONObject()
            val arr = JSONArray()
            synchronized(buildLock) {
                pools.values.forEach { p ->
                    arr.put(JSONObject()
                        .put("artist", p.artist)
                        .put("savedAt", now - (clock - p.at))
                        .put("candidates", JSONArray().apply {
                            p.candidates.forEach { c -> put(JSONObject().put("source", c.source).put("track", c.track.toJson())) }
                        }))
                }
            }
            o.put("pools", arr)
            // The newest matches only: a few thousand would be pointless weight.
            val matches = synchronized(matched) { matched.entries.map { it.key to it.value } }
            o.put("matched", JSONObject().apply { matches.forEach { (k, t) -> put(k, t.toJson()) } })
            o.put("unmatched", JSONObject().apply { unmatched.forEach { (k, at) -> put(k, at) } })
            val f = cacheFile(context)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        }.onFailure { DLog.w(TAG, "could not save the radio cache", it) }
    }

    // ---------------------------------------------------------------- pool

    private val buildLock = Any()

    private val builders = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "CabinEQ-RadioPool").apply { isDaemon = true }
    }

    private fun poolFor(context: Context, artist: String): List<Candidate>? {
        loadCache(context)
        val k = artist.lowercase()
        synchronized(buildLock) {
            pools[k]?.let { if (SystemClock.elapsedRealtime() - it.at < CACHE_TTL_MS) return it.candidates }
        }
        // Built outside the lock: a build is a few seconds of network, and the lock also guards
        // reads and saves that must not wait behind it (a radio pick, the background matcher).
        val started = SystemClock.elapsedRealtime()
        val built = buildPool(context, artist) ?: return null
        synchronized(buildLock) { pools[k] = Pool(artist, started, built) }
        DLog.i(TAG, "pool for $artist built in ${SystemClock.elapsedRealtime() - started} ms")
        saveCache(context)
        return built
    }

    /**
     * Deezer around [artist], all requests at once: the whole build takes about as long as its
     * slowest request (a second or two), not the sum of two dozen. Nebula is only used when
     * Deezer does not know the artist at all.
     */
    private fun buildPool(context: Context, artist: String): List<Candidate>? {
        val seedId = runCatching { Discover.artistId(artist) }.getOrNull()
        if (seedId == null) return nebulaPool(context, artist)

        val profile = Taste.profile(context)
        val seedKey = primaryArtist(artist)?.lowercase()
        val tasteArtists = profile.topArtists(6)
            .mapNotNull { primaryArtist(it.first) }
            .filter { it.lowercase() != seedKey }
            .take(2)

        val parts = ArrayList<Callable<List<Candidate>>>()
        // A. the seed's own best-known songs.
        parts += Callable { Discover.top(seedId, 20).map { Candidate(it, "artist") } }
        // C. Deezer around the seed: its radio, and the top songs of similar artists.
        parts += Callable { Discover.radio(seedId).map { Candidate(it, "similar") } }
        parts += Callable {
            Discover.topOf(Discover.related(seedId, 10).take(8), 4).map { Candidate(it, "similar") }
        }
        // D. Deezer around your own favourites: discovery that follows your taste.
        tasteArtists.forEach { name ->
            parts += Callable {
                val id = Discover.artistId(name) ?: return@Callable emptyList<Candidate>()
                Discover.topOf(Discover.related(id, 6).take(4), 3).map { Candidate(it, "taste") }
            }
        }
        val futures = parts.map { builders.submit(it) }
        val out = futures.flatMap { f -> runCatching { f.get(20, TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
        val distinct = out.distinctBy { key(it.track) }
        if (distinct.isEmpty()) return nebulaPool(context, artist)
        DLog.i(
            TAG,
            "pool for $artist: ${distinct.size} songs — same artist=${distinct.count { it.source == "artist" }}, " +
                "other artists=${distinct.count { it.source != "artist" }}, taste seeds=$tasteArtists"
        )
        return distinct
    }

    /** The old way, for an artist Deezer does not know: Nebula's search and artist page. */
    private fun nebulaPool(context: Context, artist: String): List<Candidate>? {
        val link = Settings(context).addonLink
        if (link.isBlank()) return null
        val addon = EclipseAddon(link, MATCH_TIMEOUT_MS)
        val results = runCatching { addon.search(artist, 10) }.getOrNull() ?: return null
        val detail = results.artists.firstOrNull { it.name.equals(artist, ignoreCase = true) }
            ?.let { runCatching { addon.artist(it.id) }.getOrNull() }
        val out = (detail?.topTracks.orEmpty() + results.tracks.filter { it.artist.contains(artist, ignoreCase = true) })
            .map { Candidate(it.toTrack(), "artist") }
            .distinctBy { key(it.track) }
        DLog.i(TAG, "pool for $artist (Nebula, not on Deezer): ${out.size} songs")
        return out.ifEmpty { null }
    }

    /** "Daft Punk, Julian Casablancas" / "X feat. Y" -> "Daft Punk" (search needs the primary). */
    /**
     * The artist a song stands for here: the credited one the listener likes, not simply the first
     * listed, and never one they dropped. A session keeps the one it started with.
     */
    private fun lead(context: Context, t: Track?): String? {
        if (t == null) return null
        val p = Taste.profile(context)
        session?.seed?.let { s ->
            if (!p.isDropped(s) && dev.alamo3.cabineq.music.SongKey.names(t.title, t.artist).any { it.equals(s, ignoreCase = true) }) return s
        }
        return primaryArtist(p.lead(t))
    }

    /** An artist was dropped: stop following them at once. */
    fun artistDropped(name: String) {
        session?.forget(name)
        DLog.i(TAG, "dropped an artist; anchors ${session?.anchors()}")
    }

    private fun primaryArtist(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val head = raw
            .split(',').first()
            .split(Regex("(?i)\\s+feat\\.?\\s+")).first()
            .split('&').first()
            .trim()
        return head.ifBlank { raw.trim() }.ifBlank { null }
    }
}

internal object RadioTestHooks {
    /** Stands in for YouTube Music's radio (null in the app). */
    @Volatile var station: ((Track) -> List<Track>)? = null
}
