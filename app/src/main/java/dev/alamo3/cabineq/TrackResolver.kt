package dev.alamo3.cabineq

import android.content.Context
import dev.alamo3.cabineq.addon.EclipseAddon
import dev.alamo3.cabineq.torbox.TorBoxClient
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Turns a [Track] into a stream URL.
 *
 * Runs on the player's worker thread and may block for minutes: while TorBox is still caching a
 * track the addon answers 503 and this waits it out. [onNote] gets human-readable progress for
 * the UI; [isCancelled] lets a skip abandon the wait.
 *
 * Sources are configured in [Settings], so a track restored from a saved queue resolves exactly
 * like a fresh one instead of holding onto a screen's addon instance.
 */
/**
 * Fakes for the resolver tests: Nebula and YouTube answers (and their timing) decided by the test.
 * Both null in the app.
 */
internal object ResolverTestHooks {
    /** Stands in for Nebula: return a link, sleep, or throw (AddonNotReady, AddonException 404...). */
    @Volatile var nebula: ((Track, waitIfPending: Boolean) -> TrackResolver.Resolved)? = null
    /** Stands in for the YouTube companion: a link, or null for "no copy". */
    @Volatile var youtube: ((Track, urgent: Boolean) -> YouTubeCompanion.Link?)? = null

    fun reset() { nebula = null; youtube = null; TrackResolver.resetForTests() }
}

object TrackResolver {

    /**
     * Songs already found on the addon, by media id. The prefetch matches a discovered song a few
     * minutes before it plays; without this the player repeated the same two or three searches at
     * the moment it needed the audio, which is where the silence between songs came from.
     */
    private val foundOnAddon = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** A playable URL plus what the source claims it is (the addon tells us; TorBox doesn't). */
    class Resolved(
        val url: String,
        val quality: String? = null,
        /** Request headers the link needs (YouTube's links come with some). */
        val headers: Map<String, String> = emptyMap(),
        /** Where it came from, for what the player says while connecting. */
        val via: String = "TorBox",
    )

    // Links already asked for, by song. TorBox documents its download links as valid for 3 hours
    // (reports from the field say some die sooner, around half an hour), so a link is reused for
    // ten minutes: long enough that a song looked up ahead of its turn starts without the ~1 s
    // look-up, short enough to be well inside either figure. A link that is refused anyway is
    // dropped by [forget] and fetched again.
    private class Cached(val url: String, val quality: String?, val at: Long, val headers: Map<String, String> = emptyMap(), val via: String = "TorBox")
    private val linkCache = ConcurrentHashMap<String, Cached>()
    private const val LINK_TTL_MS = 10 * 60_000L
    /** YouTube's links stay valid about 6 hours: kept for 5, so replays and skips back are instant. */
    private const val YOUTUBE_TTL_MS = 5 * 3600_000L
    fun ttlFor(via: String): Long = if (via == "YouTube") YOUTUBE_TTL_MS else LINK_TTL_MS
    private val warmPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "CabinEQ-Warm").apply { isDaemon = true }
    }

    private fun cachedLink(track: Track): Cached? =
        linkCache[track.mediaId]?.takeIf { SystemClock.elapsedRealtime() - it.at < ttlFor(it.via) }

    /** Tests: forget every cached link, lookup and failure. */
    internal fun resetForTests() {
        linkCache.clear(); youtubeAhead.clear(); failedUntil.clear(); failures.clear(); inFlight.clear(); stages.clear()
    }

    /** A link that failed must not be handed out again. */
    fun forget(track: Track) {
        linkCache.remove(track.mediaId)
        youtubeAhead.remove(track.mediaId)
    }

    /**
     * The YouTube link [dead] stopped working partway through [track]: another link to the same
     * stream from a different YouTube app (asking the same one again tends to end at the same
     * place). It replaces the dead one everywhere. Null when there is none.
     */
    fun renewYouTube(context: Context, track: Track, dead: android.net.Uri): Resolved? {
        forget(track)
        val app = dead.getQueryParameter("c").orEmpty()
        val itag = dead.getQueryParameter("itag")?.toIntOrNull() ?: 0
        DLog.i("CabinEQ/Resolve", "\"${track.title}\": YouTube's link stopped working (from $app); asking another app")
        return try {
            val l = ResolverTestHooks.youtube?.let { f -> f(track, true) }
                ?: YouTubeCompanion.resolve(context, track, avoid = app.ifBlank { "?" }, itag = itag)
            Resolved(l.url, l.quality, l.headers, via = "YouTube")
                .also { linkCache[track.mediaId] = Cached(it.url, it.quality, SystemClock.elapsedRealtime(), it.headers, it.via) }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            DLog.i("CabinEQ/Resolve", "\"${track.title}\": no other link: ${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    /**
     * YouTube links fetched ahead of time, apart from [linkCache]: a link waiting here does not
     * make the song play from YouTube — Nebula still gets its head start and its copy wins when
     * it has one. It only means that when YouTube is needed, it answers at once.
     */
    private val youtubeAhead = ConcurrentHashMap<String, Cached>()
    /** Refetched when older than this (YouTube's links last about 6 hours). */
    private const val YOUTUBE_AHEAD_FRESH_MS = 4 * 3600_000L

    fun hasYouTubeAhead(track: Track): Boolean {
        val now = SystemClock.elapsedRealtime()
        return youtubeAhead[track.mediaId]?.let { now - it.at < YOUTUBE_AHEAD_FRESH_MS } == true ||
            linkCache[track.mediaId]?.let { it.via == "YouTube" && now - it.at < YOUTUBE_AHEAD_FRESH_MS } == true
    }

    /** Fetches and keeps a YouTube link for [track] for later (look-ahead). False if it has none. */
    fun prefetchYouTube(context: Context, track: Track): Boolean {
        if (hasYouTubeAhead(track)) return true
        if (failedUntil[track.mediaId]?.let { SystemClock.elapsedRealtime() < it } == true) return false
        return try {
            // Nobody is waiting for this one: give yt-dlp time (it takes ~20 s on a phone now),
            // rather than timing out at 25 s and throwing the finished work away.
            val l = ResolverTestHooks.youtube?.let { f -> f(track, false) ?: throw IllegalStateException("no YouTube copy") }
                ?: YouTubeCompanion.resolve(context, track, timeoutMs = 90_000L, urgent = false)
            youtubeAhead[track.mediaId] = Cached(l.url, l.quality, SystemClock.elapsedRealtime(), l.headers, "YouTube")
            true
        } catch (e: InterruptedException) {
            false
        } catch (e: Exception) {
            DLog.i("CabinEQ/Resolve", "\"${track.title}\": YouTube ahead ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Looks the links up in the background, so that tapping one of these songs starts at once.
     * Meant for songs the listener has already played (their audio is on the source already): a
     * look-up that finds a song still being prepared is dropped, not waited for.
     */
    fun warm(context: Context, tracks: List<Track>) {
        val app = context.applicationContext
        for (track in tracks) {
            if (track.streamUrl != null || cachedLink(track) != null) continue
            warmPool.execute {
                runCatching { resolve(app, track, { }, { false }, 15_000L, waitIfPending = false) }
            }
        }
    }

    fun resolve(
        context: Context,
        track: Track,
        onNote: (String?) -> Unit,
        isCancelled: () -> Boolean,
        maxWaitMs: Long = 5 * 60_000L,
        /** False: throw [dev.alamo3.cabineq.addon.AddonNotReady] when the source is still caching. */
        waitIfPending: Boolean = true,
        /** False for look-ahead and downloads: they wait behind the song being played. */
        urgent: Boolean = true,
    ): Resolved {
        track.streamUrl?.let { return Resolved(it) }
        if (track.source != Track.Source.ADDON) return resolveInner(context, track, onNote, isCancelled, maxWaitMs, waitIfPending, urgent)
        // A song neither source could play a moment ago: look-ahead does not ask again and again
        // (each ask is a Nebula lookup and a yt-dlp run, and they crowded out the songs that
        // could play). The song itself, when it comes up, still tries.
        if (!urgent) failedUntil[track.mediaId]?.let { until ->
            if (SystemClock.elapsedRealtime() < until) throw IllegalStateException("“${track.title}” couldn't be played a moment ago")
        }
        // The same song already being looked up (usually by look-ahead, moments before it is
        // needed): wait for that answer instead of starting a second Nebula lookup and yt-dlp run
        // alongside it. One song was resolved twice in parallel, ~20 s each, while the player hung.
        val mine = java.util.concurrent.CompletableFuture<Resolved>()
        val running = inFlight.putIfAbsent(track.mediaId, mine)
        if (running != null) {
            joinRunning(running, isCancelled) { stages[track.mediaId]?.let(onNote) }?.let { return it }
            // It failed (e.g. look-ahead doesn't wait for TorBox): try ourselves, our own way.
            return resolve(context, track, onNote, isCancelled, maxWaitMs, waitIfPending, urgent)
        }
        // What this lookup is doing, so a second asker (the song coming up while look-ahead is
        // still on it) can show it too instead of a vague "waiting".
        val noting: (String?) -> Unit = { n -> if (n == null) stages.remove(track.mediaId) else stages[track.mediaId] = n; onNote(n) }
        try {
            return resolveInner(context, track, noting, isCancelled, maxWaitMs, waitIfPending, urgent)
                .also { failedUntil.remove(track.mediaId); failures.remove(track.mediaId); mine.complete(it) }
        } catch (e: InterruptedException) {
            mine.completeExceptionally(e)
            throw e
        } catch (e: dev.alamo3.cabineq.addon.AddonNotReady) {
            mine.completeExceptionally(e)
            throw e
        } catch (e: Exception) {
            mine.completeExceptionally(e)
            if (!isCancelled()) {
                val n = (failures[track.mediaId] ?: 0) + 1
                failures[track.mediaId] = n
                // 2 minutes, then 10, then 30: a source that is down for a moment gets retried.
                val backoff = when (n) { 1 -> 2 * 60_000L; 2 -> 10 * 60_000L; else -> 30 * 60_000L }
                failedUntil[track.mediaId] = SystemClock.elapsedRealtime() + backoff
                // A radio pick matched on Nebula earlier whose copy is gone: never offered again.
                if ((e as? dev.alamo3.cabineq.addon.AddonException)?.status == 404 || (e.message ?: "").contains("no playable copy", ignoreCase = true)) {
                    Radio.forgetMatch(track)
                }
            }
            throw e
        } finally {
            inFlight.remove(track.mediaId, mine)
            stages.remove(track.mediaId)
        }
    }

    /** The latest status note of each lookup in progress. */
    private val stages = ConcurrentHashMap<String, String>()

    /** Lookups in progress, by song: a second ask for the same song shares the first one's answer. */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Resolved>>()

    /** The running lookup's answer, or null if it failed; gives up when [isCancelled]. */
    private fun joinRunning(
        running: java.util.concurrent.CompletableFuture<Resolved>,
        isCancelled: () -> Boolean,
        showStage: () -> Unit,
    ): Resolved? {
        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            showStage()
            try {
                return running.get(250, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                // still running
            } catch (e: java.util.concurrent.ExecutionException) {
                return null
            } catch (e: java.util.concurrent.CancellationException) {
                return null
            }
        }
    }

    private val failedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun resolveInner(
        context: Context,
        track: Track,
        onNote: (String?) -> Unit,
        isCancelled: () -> Boolean,
        maxWaitMs: Long,
        waitIfPending: Boolean,
        urgent: Boolean,
    ): Resolved {
        val settings = Settings(context)
        return when (track.source) {
            Track.Source.ADDON -> {
                val link = if (ResolverTestHooks.nebula != null) "test://nebula" else settings.addonLink
                cachedLink(track)?.let { return Resolved(it.url, it.quality, it.headers, it.via) }
                val youtube = ResolverTestHooks.youtube != null || YouTubeCompanion.usable(context)
                // A song picked from YouTube's own results: that video, Nebula only if it fails.
                if (track.youtubeId != null && YouTubeCompanion.installed(context)) {
                    fromYouTube(context, track, onNote, urgent)?.let { return it }
                    if (link.isBlank()) throw IllegalStateException("YouTube couldn't play “${track.title}”")
                }
                if (link.isBlank()) {
                    // No Nebula: YouTube alone, when the companion is there.
                    if (youtube) fromYouTube(context, track, onNote, urgent)?.let { return it }
                    throw IllegalStateException("Connect Nebula in Settings to play this")
                }
                // YouTube first, when chosen: Nebula only if YouTube has nothing.
                if (youtube && settings.youtubeSource == Settings.YOUTUBE_FIRST) {
                    fromYouTube(context, track, onNote, urgent)?.let { return it }
                }
                if (youtube) return race(context, link, track, onNote, isCancelled, maxWaitMs, waitIfPending, urgent)
                fromNebula(context, link, track, onNote, isCancelled, maxWaitMs, waitIfPending)
            }
            Track.Source.TORBOX -> {
                if (track.torrentId == 0 || track.fileId == 0) {
                    throw IllegalStateException("“${track.title}” has no TorBox file")
                }
                val key = settings.torboxApiKey
                if (key.isBlank()) throw IllegalStateException("Add your TorBox API key in Settings")
                Resolved(TorBoxClient(key).requestDownloadUrl(track.torrentId, track.fileId))
            }
        }
    }

    private val racers = Executors.newCachedThreadPool { r -> Thread(r, "CabinEQ-Race").apply { isDaemon = true } }
    /** Nebula's head start: a cached song answers well inside it and plays in its own quality. */
    private const val HEAD_START_MS = 2_000L

    /**
     * Nebula first, YouTube in parallel: Nebula gets [HEAD_START_MS]; if it has no link by then
     * (no match yet, no source, slow, or TorBox still caching), YouTube starts too and whichever
     * is ready first plays — Nebula's if both are. Before this, YouTube only started after
     * Nebula gave up, which with Nebula timing out could be 30 s of silence.
     */
    private fun race(
        context: Context,
        link: String,
        track: Track,
        onNote: (String?) -> Unit,
        isCancelled: () -> Boolean,
        maxWaitMs: Long,
        waitIfPending: Boolean,
        urgent: Boolean = true,
    ): Resolved {
        val outcome = SourceRace<Resolved>(racers, HEAD_START_MS).run(
            primary = { fromNebula(context, link, track, onNote, isCancelled, maxWaitMs, waitIfPending = false) },
            secondary = { fromYouTube(context, track, onNote, urgent) },
            isCancelled = isCancelled,
            onPrimaryError = { e ->
                DLog.i("CabinEQ/Resolve", "\"${track.title}\": Nebula ${dev.alamo3.cabineq.player.SourceTrouble.of(e).describe(e)}")
                // Say what is going on rather than "waiting on Nebula" while YouTube is the one working.
                onNote(
                    if (e is dev.alamo3.cabineq.addon.AddonNotReady) "TorBox is still downloading it — getting it from YouTube…"
                    else "Not ready on Nebula — getting it from YouTube…"
                )
            },
        )
        return when (outcome) {
            is SourceRace.Outcome.Primary -> outcome.value
            is SourceRace.Outcome.Secondary -> outcome.value
            is SourceRace.Outcome.PrimaryFailed -> {
                val e = outcome.error
                // Neither: Nebula's own way, waiting for TorBox to cache if that was the problem.
                if (e is dev.alamo3.cabineq.addon.AddonNotReady && waitIfPending) {
                    fromNebula(context, link, track, onNote, isCancelled, maxWaitMs, waitIfPending = true)
                } else throw e
            }
        }
    }

    /** YouTube through the companion; null when it has no suitable recording or fails. */
    private fun fromYouTube(context: Context, track: Track, onNote: (String?) -> Unit, urgent: Boolean = true): Resolved? {
        // Fetched ahead of time: no lookup at all.
        youtubeAhead[track.mediaId]?.takeIf { SystemClock.elapsedRealtime() - it.at < YOUTUBE_TTL_MS }?.let { c ->
            return Resolved(c.url, c.quality, c.headers, via = "YouTube")
                .also { linkCache[track.mediaId] = c }
        }
        onNote("Finding it on YouTube…")
        return try {
            val l = ResolverTestHooks.youtube?.let { f -> f(track, urgent) ?: throw YouTubeCompanion.NotFound("no YouTube copy") }
                ?: YouTubeCompanion.resolve(context, track, urgent = urgent)
            Resolved(l.url, l.quality, l.headers, via = "YouTube")
                .also { linkCache[track.mediaId] = Cached(it.url, it.quality, SystemClock.elapsedRealtime(), it.headers, it.via) }
        } catch (e: InterruptedException) {
            null                                    // Nebula won the race: not a failure
        } catch (e: Exception) {
            DLog.i("CabinEQ/Resolve", "\"${track.title}\": YouTube ${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    private fun fromNebula(
        context: Context,
        link: String,
        track: Track,
        onNote: (String?) -> Unit,
        isCancelled: () -> Boolean,
        maxWaitMs: Long,
        waitIfPending: Boolean,
    ): Resolved {
        ResolverTestHooks.nebula?.let { return it(track, waitIfPending) }
        // A discovered song (Discover) is only a title and artist until now: find the
        // same recording on the addon right before it plays.
        val id = track.sourceId
            ?: foundOnAddon[track.mediaId]
            ?: dev.alamo3.cabineq.music.AddonMatch.find(EclipseAddon(link), track)?.id
                ?.also { foundOnAddon[track.mediaId] = it }
            ?: throw IllegalStateException("Couldn't find “${track.title}” on Nebula")
        return EclipseAddon(link).resolveStream(
            trackId = id,
            maxWaitMs = maxWaitMs,
            isCancelled = isCancelled,
            onNotice = { onNote(describe(it)) },
            waitIfPending = waitIfPending,
        ).let { Resolved(it.url, it.quality) }
            .also { linkCache[track.mediaId] = Cached(it.url, it.quality, SystemClock.elapsedRealtime()) }
    }

    /** e.g. "TorBox: caching this track (42%)" */
    private fun describe(n: EclipseAddon.Notice?): String {
        if (n == null) return "Preparing…"
        val who = listOfNotNull(n.title, n.message).joinToString(": ").ifBlank { "Preparing…" }
        val percent = n.progress?.let { p ->
            val pct = if (p <= 1.0) p * 100 else p
            String.format(Locale.US, " (%.0f%%)", pct)
        }.orEmpty()
        return who + percent
    }
}
