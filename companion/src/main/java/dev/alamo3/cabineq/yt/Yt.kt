package dev.alamo3.cabineq.yt

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * yt-dlp on the phone: finds the official audio of a song on YouTube and returns a playable link.
 *
 * Two yt-dlp runs per song: a flat search (titles, channels, lengths only — fast), then the chosen
 * video's audio formats. The search result is remembered per song, so the second time a song is
 * asked for only the second run happens. Nothing is converted: the link is YouTube's own audio
 * (Opus or AAC), which CabinEQ's player streams and runs through its DSP.
 */
object Yt {
    private const val TAG = "CabinEQYt/Yt"
    private const val CHOSEN_VERSION = 2

    class Result(
        val url: String,
        val headers: Map<String, String>,
        val videoId: String,
        val title: String,
        val channel: String,
        val durationSec: Int,
        val quality: String,
        /** How long the yt-dlp run (or the fast path) itself took (ms). */
        val ytMs: Long = 0,
        /** "fast" (YouTube's player API) or "yt-dlp". */
        val path: String = "yt-dlp",
    )

    class NotFound(message: String) : Exception(message)

    /** What a yt-dlp error means, read from its message. */
    enum class Failure {
        /** yt-dlp no longer understands YouTube (YouTube changed): a newer yt-dlp usually fixes it. */
        OUTDATED,
        /** This video can't be played (private, removed, region, age): pick another video. */
        UNAVAILABLE,
        /** The network: try again later, nothing to update. */
        NETWORK,
        OTHER;

        companion object {
            fun of(message: String?): Failure {
                val m = message.orEmpty().lowercase(Locale.ROOT)
                return when {
                    UNAVAILABLE_SIGNS.any { it in m } -> UNAVAILABLE
                    NETWORK_SIGNS.any { it in m } -> NETWORK
                    OUTDATED_SIGNS.any { it in m } -> OUTDATED
                    else -> OTHER
                }
            }
            // yt-dlp's own words when its YouTube extractor is behind ("please report this issue
            // ... Confirm you are on the latest version"), and the usual breakages.
            private val OUTDATED_SIGNS = listOf(
                "latest version", "report this issue", "unable to extract", "nsig", "signature",
                "failed to extract", "player response", "requested format is not available",
                "http error 403", "sign in to confirm", "po token", "no video formats",
            )
            private val UNAVAILABLE_SIGNS = listOf(
                "video unavailable", "private video", "has been removed", "not available in your country",
                "age-restricted", "confirm your age", "members-only", "copyright", "this video is not available",
                "account associated with this video has been terminated", "premieres in",
            )
            private val NETWORK_SIGNS = listOf(
                "unable to download webpage", "timed out", "temporary failure in name resolution",
                "network is unreachable", "connection reset", "connection refused", "no address associated",
            )
        }
    }

    /** yt-dlp runs share this; an update takes it exclusively so the binary isn't swapped mid-run. */
    private val ytLock = java.util.concurrent.locks.ReentrantReadWriteLock(true)   // fair: an update is not starved by a stream of runs
    @Volatile private var lastErrorCheckAt = 0L
    /** At most one update check driven by errors per this long: they are a GitHub request each. */
    private const val ERROR_CHECK_GAP_MS = 20 * 60_000L
    private const val DAY_MS = 24 * 3600_000L

    private val lastErr = ThreadLocal<String?>()

    /** yt-dlp's warnings from the last run on this thread (e.g. why it was slow), short. */
    fun lastWarning(): String? = lastErr.get()?.lineSequence()
        ?.filter { "WARNING" in it }?.map { it.removePrefix("WARNING: ").trim() }?.distinct()?.toList()
        ?.takeLast(2)?.joinToString(" | ")?.take(300)?.ifBlank { null }

    private fun run(req: YoutubeDLRequest): String =
        ytLock.readLock().let { l ->
            l.lock()
            try {
                val r = YoutubeDL.getInstance().execute(req)
                lastErr.set(r.err)
                r.out
            } finally { l.unlock() }
        }

    /**
     * yt-dlp failed in a way that says it is out of date: update it now (not at most once a day)
     * and say whether a newer version was installed, so the request can be tried again.
     */
    private fun updateAfterError(context: Context, why: String?): Boolean {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (now - lastErrorCheckAt < ERROR_CHECK_GAP_MS) return false
            lastErrorCheckAt = now
        }
        Log.i(TAG, "yt-dlp looks out of date (${why?.lineSequence()?.lastOrNull { it.isNotBlank() }?.take(160)}); checking for an update")
        val text = update(context)
        return "DONE" in text.uppercase(Locale.ROOT)
    }

    /** A daily check even when the companion stays running for days (it used to be at start only). */
    private fun dailyCheck(context: Context) {
        val prefs = context.getSharedPreferences("yt", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("updatedAt", 0) < DAY_MS) return
        prefs.edit().putLong("updatedAt", System.currentTimeMillis()).apply()   // one at a time
        Thread { runCatching { update(context) } }.start()
    }

    private val ready = CountDownLatch(1)
    @Volatile var initError: String? = null
        private set
    @Volatile var lastUpdate: String? = null
        private set

    /** Song key -> chosen video id ("" = searched, nothing suitable). */
    private val chosen = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            Log.i(TAG, "yt-dlp ready")
        } catch (e: Exception) {
            initError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "yt-dlp failed to start", e)
        } finally {
            ready.countDown()
        }
        val prefs = context.getSharedPreferences("yt", Context.MODE_PRIVATE)
        // Picks made by an older matcher may be wrong (v2 requires the whole title): start over.
        if (prefs.getInt("chosenVersion", 1) != CHOSEN_VERSION) {
            prefs.edit().remove("chosen").putInt("chosenVersion", CHOSEN_VERSION).apply()
        }
        prefs.getString("chosen", null)?.let { s ->
            runCatching { val o = JSONObject(s); o.keys().forEach { k -> chosen[k] = o.getString(k) } }
        }
    }

    private fun awaitReady() {
        if (!ready.await(60, TimeUnit.SECONDS)) throw IllegalStateException("yt-dlp is still starting")
        initError?.let { throw IllegalStateException("yt-dlp failed to start: $it") }
    }

    /** Updates yt-dlp from its GitHub releases. Returns what happened, for the status screen. */
    fun update(context: Context): String {
        awaitReady()
        val w = ytLock.writeLock()
        val status = runCatching {
            w.lock()
            try { YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext) } finally { w.unlock() }
        }
        val text = status.fold({ "yt-dlp: ${it ?: "checked"}" }, { "yt-dlp update failed: ${it.message}" })
        lastUpdate = text
        context.getSharedPreferences("yt", Context.MODE_PRIVATE).edit()
            .putLong("updatedAt", System.currentTimeMillis()).putString("updateText", text).apply()
        Log.i(TAG, text)
        return text
    }

    /**
     * A playable link for a song. With [videoId] (a YouTube result the user tapped) that exact
     * video; otherwise the best match for title, artist and length.
     */
    fun resolve(
        context: Context, title: String, artist: String?, durationSec: Int?, videoId: String? = null,
        /** The YouTube app whose link just died, and the exact stream wanted instead (see [FastPath]). */
        avoid: String? = null, itag: Int = 0,
    ): Result {
        dailyCheck(context)
        if (!videoId.isNullOrBlank()) return audioChecked(context, videoId, avoid, itag)
        val id = idFor(context, title, artist, durationSec) ?: throw NotFound("No matching song on YouTube")
        return try {
            audioChecked(context, id, avoid, itag)
        } catch (e: Exception) {
            // This video can't be played: forget it, so the next try picks another one.
            if (Failure.of(e.message) == Failure.UNAVAILABLE) forget(context, title, artist)
            throw e
        }
    }

    /** YouTube Music's radio for a song: by its video, or by finding the video first. */
    fun radio(context: Context, title: String, artist: String?, durationSec: Int?, videoId: String?): List<YtmSearch.Song> {
        val id = videoId?.takeIf { it.isNotBlank() } ?: idFor(context, title, artist, durationSec)
            ?: throw NotFound("No matching song on YouTube")
        return YtmRadio.songs(id)
    }

    /**
     * A playlist's songs. yt-dlp knows the whole list and its name; YouTube Music's own answer has
     * the proper artists and albums. Either alone will do.
     */
    fun playlist(listId: String, limit: Int): YtmRadio.Playlist {
        require(listId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "not a playlist link" }
        val music = runCatching { YtmRadio.playlist(listId, limit) }
            .onFailure { Log.w(TAG, "playlist from YouTube Music: ${it.message}") }.getOrNull()
        val listed = runCatching {
            awaitReady()
            val req = YoutubeDLRequest("https://www.youtube.com/playlist?list=$listId")
            req.addOption("--flat-playlist")
            req.addOption("--dump-single-json")
            req.addOption("--no-warnings")
            req.addOption("--playlist-end", limit.toString())
            readListing(JSONObject(run(req)))
        }.onFailure { Log.w(TAG, "playlist from yt-dlp: ${it.message}") }.getOrNull()
        val merged = mergeListing(listed, music)
        if (merged.songs.isEmpty()) throw NotFound("Couldn't read that playlist. It has to be public or unlisted.")
        return merged
    }

    internal fun readListing(o: JSONObject): YtmRadio.Playlist {
        val entries = o.optJSONArray("entries")
        val songs = (0 until (entries?.length() ?: 0)).mapNotNull { i ->
            val e = entries!!.optJSONObject(i) ?: return@mapNotNull null
            fun s(k: String) = if (e.isNull(k)) "" else e.optString(k)
            val id = s("id").ifBlank { return@mapNotNull null }
            val title = s("title").ifBlank { return@mapNotNull null }
            if (title == "[Private video]" || title == "[Deleted video]") return@mapNotNull null
            val channel = s("channel").ifBlank { s("uploader") }
            YtmSearch.Song(id, title, channel.removeSuffix(" - Topic"), null, e.optDouble("duration", 0.0).takeIf { it > 0 }?.toInt(),
                "https://i.ytimg.com/vi/$id/hqdefault.jpg", isSong = channel.endsWith(" - Topic"))
        }
        return YtmRadio.Playlist(o.optString("title").takeIf { it.isNotBlank() }, songs)
    }

    internal fun mergeListing(listed: YtmRadio.Playlist?, music: YtmRadio.Playlist?): YtmRadio.Playlist {
        val better = music?.songs.orEmpty().associateBy { it.videoId }
        val songs = listed?.songs.orEmpty().map { better[it.videoId] ?: it } + music?.songs.orEmpty()
        return YtmRadio.Playlist(listed?.name ?: music?.name, songs.distinctBy { it.videoId })
    }

    /** The video for a song: the one chosen before, or searched for now. Null when there is none. */
    private fun idFor(context: Context, title: String, artist: String?, durationSec: Int?): String? {
        val key = songKey(title, artist)
        var id = chosen[key]
        if (id == null) {
            // YouTube Music's own search first (fast, official audio); yt-dlp's as the fallback.
            id = runCatching { musicSearch(title, artist, durationSec) }
                .onFailure { Log.w(TAG, "YouTube Music search failed: ${it.message}") }
                .getOrNull()
                ?: run { awaitReady(); search(title, artist, durationSec) }
                ?: ""
            chosen[key] = id
            // "Nothing found" is remembered only until the companion restarts: YouTube gets new
            // uploads, and a search that failed for a network reason must not stick for good.
            if (id.isNotEmpty()) save(context)
        }
        return id.ifEmpty { null }
    }

    /**
     * [audio], and when yt-dlp's error says it is out of date: update it on the spot and try once
     * more. A song that simply isn't there, or a dropped connection, never triggers an update.
     */
    private fun audioChecked(context: Context, id: String, avoid: String? = null, itag: Int = 0): Result = FastPath.audio(id, avoid, itag) ?: try {
        awaitReady()        // only yt-dlp needs it: the fast path answers while Python is still unpacking
        audio(id)
    } catch (e: Exception) {
        val kind = Failure.of(e.message)
        Log.w(TAG, "yt-dlp failed for $id ($kind): ${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}")
        if (kind == Failure.OUTDATED && updateAfterError(context, e.message)) {
            Log.i(TAG, "yt-dlp updated; trying $id again")
            audio(id)
        } else throw e
    }

    /** The same song signed out and with the account, for the test on the main screen. */
    fun videoFor(context: Context, title: String, artist: String?): String =
        idFor(context, title, artist, null) ?: throw NotFound("No matching song on YouTube")

    /** Forgets the video chosen for a song (it turned out wrong or unplayable). */
    fun forget(context: Context, title: String, artist: String?) {
        chosen.remove(songKey(title, artist))
        save(context)
    }

    private fun save(context: Context) {
        val o = JSONObject()
        chosen.entries.filter { it.value.isNotEmpty() }.takeLast(5000).forEach { (k, v) -> o.put(k, v) }
        context.getSharedPreferences("yt", Context.MODE_PRIVATE).edit().putString("chosen", o.toString()).apply()
    }

    // ---------------------------------------------------------------- search

    /**
     * YouTube Music's songs AND videos for [query], ranked by how much of the query they contain.
     * Songs alone miss remixes, bootlegs and uploads that only exist as videos ("clarity
     * vicetone" is a video), and the songs list happily fills up with anything titled "Clarity".
     */
    fun searchAll(query: String, limit: Int): List<YtmSearch.Song> {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val songs = pool.submit<List<YtmSearch.Song>> { runCatching { YtmSearch.search(query, 20, YtmSearch.SONGS) }.getOrDefault(emptyList()) }
            val videos = pool.submit<List<YtmSearch.Song>> { runCatching { YtmSearch.search(query, 20, YtmSearch.VIDEOS) }.getOrDefault(emptyList()) }
            val all = (songs.get(12, TimeUnit.SECONDS) + videos.get(12, TimeUnit.SECONDS)).distinctBy { it.videoId }
            val words = norm(query).split(' ').filter { it.length > 1 }.distinct()
            fun coverage(s: YtmSearch.Song): Double {
                if (words.isEmpty()) return 0.0
                val hay = norm(s.title + " " + s.artist)
                return words.count { it in hay }.toDouble() / words.size
            }
            // Most of the query first; among equals an official song before a video, then YouTube's order.
            return all.withIndex()
                .sortedWith(compareByDescending<IndexedValue<YtmSearch.Song>> { coverage(it.value) }
                    .thenByDescending { if (it.value.isSong) 1 else 0 }
                    .thenBy { it.index })
                .map { it.value }
                .filter { coverage(it) > 0.0 }
                .take(limit)
        } finally {
            pool.shutdownNow()
        }
    }

    /** Songs for the search screen. */
    fun searchSongs(query: String, limit: Int): List<YtmSearch.Song> = searchAll(query, limit)

    private fun musicSearch(title: String, artist: String?, durationSec: Int?): String? {
        val query = listOfNotNull(artist?.split(',')?.first()?.trim(), title).joinToString(" ")
        val candidates = searchAll(query, 20)
        if (candidates.isEmpty()) return null
        val wanted = norm(title).split(' ').filter { it.length > 1 }
        var best: Pair<String, Double>? = null
        for (s in candidates) {
            // Every word of the title must be there: "Clarity (Vicetone Remix)" is not "Clarity".
            val t = norm(s.title)
            if (wanted.any { it !in t }) continue
            // A song listed by YouTube Music is official audio: the Topic lift. Videos get none.
            val channel = if (s.isSong) s.artist + " topic" else s.artist
            val sc = score(title, artist, durationSec, s.title, channel, s.durationSec)
            Log.i(TAG, "music candidate ${s.title} / ${s.artist} (${if (s.isSong) "song" else "video"}) -> ${"%.1f".format(sc)}")
            if (best == null || sc > best.second) best = s.videoId to sc
        }
        // Nothing with the whole title: let yt-dlp's plain YouTube search have a go.
        return best?.takeIf { it.second >= 1.0 }?.first
    }

    private fun search(title: String, artist: String?, durationSec: Int?): String? {
        val query = listOfNotNull(artist?.split(',')?.first()?.trim(), title).joinToString(" ")
        val req = YoutubeDLRequest("ytsearch8:$query")
        req.addOption("--flat-playlist")
        req.addOption("--dump-single-json")
        req.addOption("--no-warnings")
        val out = run(req)
        val entries = JSONObject(out).optJSONArray("entries") ?: return null
        var best: Pair<String, Double>? = null
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val id = e.optString("id").takeIf { it.isNotBlank() } ?: continue
            val s = score(
                wantedTitle = title,
                wantedArtist = artist,
                wantedSec = durationSec,
                title = e.optString("title"),
                channel = e.optString("channel").ifBlank { e.optString("uploader") },
                sec = e.optDouble("duration", -1.0).takeIf { it > 0 }?.toInt(),
            )
            Log.i(TAG, "candidate ${e.optString("title")} / ${e.optString("channel")} -> ${"%.1f".format(s)}")
            if (best == null || s > best.second) best = id to s
        }
        return best?.takeIf { it.second >= 1.0 }?.first
    }

    private val unwanted = listOf(
        "live", "cover", "karaoke", "instrumental", "remix", "sped up", "slowed", "nightcore",
        "8d", "reaction", "acoustic", "piano version", "tutorial", "lesson", "mashup", "extended",
    )

    internal fun score(
        wantedTitle: String,
        wantedArtist: String?,
        wantedSec: Int?,
        title: String,
        channel: String,
        sec: Int?,
    ): Double {
        val t = norm(title)
        val wt = norm(wantedTitle)
        val wa = norm(wantedArtist?.split(',')?.first())
        val c = norm(channel)
        var s = 0.0
        val words = wt.split(' ').filter { it.length > 1 }
        val hit = if (words.isEmpty()) 0.0 else words.count { it in t }.toDouble() / words.size
        s += if (hit >= 0.99) 3.0 else if (hit >= 0.6) 1.0 else -4.0
        if (c.endsWith(" topic")) s += 3.0                         // YouTube Music's official audio
        if (wa.isNotEmpty() && (wa in c || wa in t)) s += 2.0
        for (w in unwanted) if (w in t && w !in wt) s -= 3.0
        if ("official video" in t || "music video" in t) s -= 0.5  // may carry intros and skits
        if (wantedSec != null && wantedSec > 0 && sec != null && sec > 0) {
            val diff = abs(sec - wantedSec)
            s += if (diff <= 3) 2.0 else if (diff <= maxOf(10, wantedSec / 20)) 1.0 else if (diff <= maxOf(20, wantedSec / 10)) -1.0 else -5.0
        }
        return s
    }

    private fun norm(s: String?): String {
        if (s.isNullOrBlank()) return ""
        val n = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        return n.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
    }

    private fun songKey(title: String, artist: String?) = norm(title) + "|" + norm(artist?.split(',')?.first())

    // ---------------------------------------------------------------- audio link

    private fun audio(id: String): Result {
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=$id")
        // Opus first (best quality per bit), then AAC, but not a thin Opus copy over a full AAC one,
        // nor YouTube's evened-out ("drc") copies; never a video stream.
        req.addOption("-f", "bestaudio[acodec=opus][abr>=80][format_id!*=drc]/bestaudio[ext=m4a][abr>=100][format_id!*=drc]/" +
            "bestaudio[format_id!*=drc]/bestaudio")
        req.addOption("--dump-single-json")
        req.addOption("--no-playlist")
        // Warnings go to stderr (not the JSON) and say why a run is slow: kept for the log.
        val t0 = System.currentTimeMillis()
        lastErr.set(null)
        val o = JSONObject(run(req))
        val ytMs = System.currentTimeMillis() - t0
        // With a single format chosen, its fields are on the top level; otherwise in requested_formats.
        val f = o.optJSONArray("requested_formats")?.optJSONObject(0) ?: o
        val url = f.optString("url").takeIf { it.startsWith("http") }
            ?: throw IllegalStateException("yt-dlp returned no audio link")
        val headers = HashMap<String, String>()
        (f.optJSONObject("http_headers") ?: o.optJSONObject("http_headers"))?.let { h ->
            h.keys().forEach { k -> headers[k] = h.optString(k) }
        }
        val codec = f.optString("acodec").substringBefore('.').ifBlank { f.optString("ext") }
        val abr = f.optDouble("abr", 0.0).toInt()
        return Result(
            url = url,
            headers = headers,
            videoId = id,
            title = o.optString("title"),
            channel = o.optString("channel").ifBlank { o.optString("uploader") },
            durationSec = o.optDouble("duration", 0.0).toInt(),
            quality = "YouTube · " + codec.uppercase(Locale.ROOT) + if (abr > 0) " $abr kbps" else "",
            ytMs = ytMs,
        )
    }
}
