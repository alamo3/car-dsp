package dev.alamo3.cabineq.yt

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.util.concurrent.Executors

/**
 * What CabinEQ binds to. Protocol (kept in step with CabinEQ's YouTubeCompanion):
 *
 *  request  what=1 (resolve), data: rid, title, artist?, durationSec (0 = unknown), replyTo set
 *           what=2 (forget a wrong pick), data: title, artist?
 *           what=3 (search), data: rid, query, limit -> results: list of {videoId, title, artist,
 *                  album?, durationSec, thumbnail?}
 *           what=4 (radio), data: rid, title, artist?, durationSec, videoId? -> results as for search:
 *                  what YouTube Music plays after that song. From build 1013; an older build would
 *                  take it for a resolve, so CabinEQ checks the build first.
 *           what=5 (playlist, from build 1015), data: rid, list (the id), limit -> results as for
 *                  search, plus name; an entry with video=true is an upload, not a listed song.
 *  A resolve may carry videoId: that exact video, no search. After a link died partway it carries
 *  avoid (the YouTube app that link came from) and itag (the stream to go on with).
 *  reply    what=1, data: rid, ok=true + url, headers (Bundle), quality, videoId, title, channel, durationSec
 *                         ok=false + error, notFound (Boolean)
 *
 * Only CabinEQ is answered: the calling app's package is checked on every request.
 */
class ResolveService : Service() {
    // The song someone is waiting for never queues behind look-ahead work: separate lanes.
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "CabinEQYt-Resolve").apply { isDaemon = true } }
    private val prefetchPool = Executors.newFixedThreadPool(1) { r -> Thread(r, "CabinEQYt-Prefetch").apply { isDaemon = true } }
    /** Urgent requests running: look-ahead holds back meanwhile (yt-dlp runs compete for the CPU). */
    private val urgentRunning = java.util.concurrent.atomic.AtomicInteger()

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo
            val data = Bundle(msg.data)
            val what = msg.what
            if (!allowed(msg.sendingUid)) {
                Log.w(TAG, "refused a request from uid ${msg.sendingUid}")
                replyTo?.let { send(it, Bundle().apply { putInt("rid", data.getInt("rid", -1)); putBoolean("ok", false); putString("error", "not allowed") }) }
                return
            }
            val prefetch = what == 1 && !data.getBoolean("urgent", true)
            val lane = if (prefetch) prefetchPool else pool
            lane.execute {
                val deadline0 = data.getLong("deadline", 0L)
                if (prefetch) {
                    // The song someone is waiting for goes first, with the CPU to itself.
                    while (urgentRunning.get() > 0 && (deadline0 == 0L || System.currentTimeMillis() < deadline0)) Thread.sleep(200)
                } else if (what == 1) urgentRunning.incrementAndGet()
                try {
                // CabinEQ stopped waiting (it gives up after its own timeout): don't spend a
                // yt-dlp run on an answer nobody will read, while newer requests queue behind it.
                val deadline = data.getLong("deadline", 0L)
                if (deadline > 0 && System.currentTimeMillis() > deadline) {
                    Log.i(TAG, "dropped an expired request for \"${data.getString("title")}\"")
                    return@execute
                }
                work(what, data, replyTo)
                } finally {
                    if (!prefetch && what == 1) urgentRunning.decrementAndGet()
                }
            }
        }
    }

    private fun allowed(uid: Int): Boolean =
        packageManager.getPackagesForUid(uid)?.any { it == CABINEQ || it.startsWith("$CABINEQ.") } == true

    private fun work(what: Int, data: Bundle, replyTo: Messenger?) {
        lastRequestAt = System.currentTimeMillis()
        val title = data.getString("title").orEmpty()
        val artist = data.getString("artist")
        if (what == 2) { Yt.forget(this, title, artist); return }
        if (what == 3) {
            songsReply(data, replyTo) { Yt.searchSongs(data.getString("query").orEmpty(), data.getInt("limit", 20)) }
            return
        }
        if (what == 4) {
            songsReply(data, replyTo) {
                Yt.radio(this, title, artist, data.getInt("durationSec", 0).takeIf { it > 0 }, data.getString("videoId"))
            }
            return
        }
        if (what == 5) {
            songsReply(data, replyTo) { reply ->
                Yt.playlist(data.getString("list").orEmpty(), data.getInt("limit", 500)).also { reply.putString("name", it.name) }.songs
            }
            return
        }
        if (what != 1) return
        // The request's id, echoed so CabinEQ can match the answer to its question.
        val reply = Bundle().apply { putInt("rid", data.getInt("rid", -1)) }
        try {
            val sec = data.getInt("durationSec", 0).takeIf { it > 0 }
            val r = Yt.resolve(this, title, artist, sec, data.getString("videoId"), data.getString("avoid"), data.getInt("itag", 0))
            reply.putBoolean("ok", true)
            reply.putString("url", r.url)
            reply.putBundle("headers", Bundle().apply { r.headers.forEach { (k, v) -> putString(k, v) } })
            reply.putString("quality", r.quality)
            reply.putString("videoId", r.videoId)
            reply.putString("title", r.title)
            reply.putString("channel", r.channel)
            reply.putInt("durationSec", r.durationSec)
            reply.putLong("ytMs", r.ytMs)
            reply.putString("path", r.path)
            if (r.path != "fast") FastPath.lastMiss()?.let { reply.putString("fastWhy", it) }
            Yt.lastWarning()?.let { reply.putString("warn", it) }
            Log.i(TAG, "\"$title\" -> ${r.videoId} (${r.channel}, ${r.quality})")
        } catch (e: Exception) {
            reply.putBoolean("ok", false)
            reply.putBoolean("notFound", e is Yt.NotFound)
            // The kind first, so CabinEQ's log tells "YouTube changed" from "no such song".
            val kind = if (e is Yt.NotFound) "not found" else Yt.Failure.of(e.message).name.lowercase()
            reply.putString("error", "[$kind] " + (e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }?.take(300) ?: e.javaClass.simpleName))
            Log.w(TAG, "\"$title\" failed: ${e.message}")
        }
        replyTo?.let { send(it, reply) }
    }

    private fun songsReply(data: Bundle, replyTo: Messenger?, find: (Bundle) -> List<YtmSearch.Song>) {
        val reply = Bundle().apply { putInt("rid", data.getInt("rid", -1)) }
        try {
            val songs = find(reply)
            reply.putBoolean("ok", true)
            reply.putParcelableArrayList("results", ArrayList(songs.map { s ->
                Bundle().apply {
                    putString("videoId", s.videoId)
                    putString("title", s.title)
                    putString("artist", s.artist)
                    putString("album", s.album)
                    putInt("durationSec", s.durationSec ?: 0)
                    putString("thumbnail", s.thumbnail)
                    if (!s.isSong) putBoolean("video", true)
                }
            }))
        } catch (e: Exception) {
            reply.putBoolean("ok", false)
            reply.putString("error", e.message ?: e.javaClass.simpleName)
        }
        replyTo?.let { send(it, reply) }
    }

    private fun send(to: Messenger, data: Bundle) {
        runCatching { to.send(Message.obtain(null, 1).apply { this.data = data }) }
    }

    private val messenger = Messenger(handler)
    override fun onBind(intent: Intent?): IBinder = messenger.binder

    companion object {
        /** When CabinEQ last asked for something: an update must not cut off a song it is loading. */
        @Volatile var lastRequestAt = 0L
        private const val TAG = "CabinEQYt/Service"
        private const val CABINEQ = "dev.alamo3.cabineq"
    }
}
