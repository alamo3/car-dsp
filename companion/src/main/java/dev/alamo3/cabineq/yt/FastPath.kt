package dev.alamo3.cabineq.yt

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * An audio link straight from YouTube's own player API, in about a second, instead of a ~20 s
 * yt-dlp run (most of which is starting Python and working through YouTube's web player).
 *
 * It asks as one of the YouTube apps that get plain stream URLs with nothing to decipher and no
 * proof-of-origin token: the Vision Pro app first (yt-dlp's own default when it has no
 * JavaScript engine, as of its Dec 2026 release), then the VR app (which since needs a token for
 * most links, but costs nothing to try). Every link is checked with a two-byte request before it
 * is handed out, and anything off returns null so yt-dlp does the job as before. YouTube changes
 * what its clients get from time to time; then this simply stops being used for a while.
 */
object FastPath {
    private const val TAG = "CabinEQYt/Fast"

    private class Client(
        val name: String, val id: Int, val version: String, val ua: String,
        val extra: Map<String, Any>,
    )

    // Copied from yt-dlp's client list (yt_dlp/extractor/youtube/_base.py), Dec 2026.
    private val CLIENTS = listOf(
        Client(
            "VISIONOS", 101, "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            mapOf("deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471"),
        ),
        // YouTube Studio for iPhone, second as in Sonora's player: plain links too, no token.
        Client(
            "IOS_PRODUCER", 92, "0.147.945",
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone", "osVersion" to "18.3.2.22D82"),
        ),
        Client(
            "ANDROID_VR", 28, "1.65.10",
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            mapOf("deviceMake" to "Oculus", "deviceModel" to "Quest 3", "androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12L"),
        ),
    )

    /** After a few misses in a row, yt-dlp alone for a while (each miss costs a second or two). */
    @Volatile private var misses = 0
    @Volatile private var offUntil = 0L
    private const val MISSES_TO_PAUSE = 3
    private const val PAUSE_MS = 30 * 60_000L

    /** Why the last attempt on this thread didn't work (for CabinEQ's log). */
    private val why = ThreadLocal<String?>()
    fun lastMiss(): String? = why.get()

    // ---- visitor data -------------------------------------------------------------------------
    // Asked with no visitor identity, YouTube answered every request "Sign in to confirm you're not
    // a bot" (LOGIN_REQUIRED), for both clients. yt-dlp passes because it first loads a YouTube page
    // and sends the visitor id that page hands out (VISITOR_DATA, as X-Goog-Visitor-Id and in the
    // client context). The same here, fetched once and kept for a few hours.
    @Volatile private var visitor: String? = null
    @Volatile private var visitorAt = 0L
    private const val VISITOR_TTL_MS = 6 * 3600_000L
    private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"

    @Synchronized private fun visitorData(refresh: Boolean = false): String? {
        if (!refresh && visitor != null && System.currentTimeMillis() - visitorAt < VISITOR_TTL_MS) return visitor
        // The small page first (what the site's service worker loads), the home page if that changed.
        val v = runCatching {
            val c = (URL("https://www.youtube.com/sw.js_data").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000; readTimeout = 5_000
                setRequestProperty("User-Agent", CLIENTS[0].ua)
            }
            val text = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
            Regex("\"(Cg[A-Za-z0-9%_+=-]{20,})\"").find(text)?.groupValues?.get(1)
        }.getOrNull() ?: runCatching {
            val c = (URL("https://www.youtube.com/").openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000; readTimeout = 10_000
                setRequestProperty("User-Agent", WEB_UA)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                // Skip the cookie-consent interstitial (no visitor data on it) in the EU and elsewhere.
                setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+")
            }
            val html = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
            Regex("\"VISITOR_DATA\"\\s*:\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        }.onFailure { Log.i(TAG, "visitor data: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
        if (v != null) { visitor = v; visitorAt = System.currentTimeMillis() }
        return v ?: visitor
    }

    /**
     * @param avoid the client whose link just stopped working: the others are asked
     * @param itag  the exact stream wanted (0: the best). A song going on from the middle needs the
     *              same file, byte for byte.
     */
    fun audio(id: String, avoid: String? = null, itag: Int = 0): Yt.Result? {
        why.set(null)
        if (System.currentTimeMillis() < offUntil) { why.set("resting after misses"); return null }
        val started = System.currentTimeMillis()
        val reasons = ArrayList<String>()
        var refreshed = false
        var poor: Poor? = null
        for (c in CLIENTS) {
            if (c.name == avoid) continue
            var r: Any = try { fetch(id, c, visitorData(), itag) } catch (e: Exception) {
                "${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}"
            }
            // Bot check: the visitor id may have gone stale; once with a fresh one.
            if (r is String && r.startsWith("LOGIN_REQUIRED") && !refreshed) {
                refreshed = true
                r = try { fetch(id, c, visitorData(refresh = true), itag) } catch (e: Exception) {
                    "${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}"
                }
            }
            // Only a thin copy here: another app may be offered a better one.
            if (r is Poor) {
                if (poor == null || r.worth > poor.worth) poor = r
                reasons.add("${c.name}: only ${r.result.quality}")
                continue
            }
            if (r is Yt.Result) {
                misses = 0
                Log.i(TAG, "$id via ${c.name} in ${System.currentTimeMillis() - started} ms")
                return r
            }
            reasons.add("${c.name}: $r")
        }
        poor?.let { misses = 0; return it.result }
        why.set(reasons.joinToString("; ").take(300))
        Log.i(TAG, "$id: ${why.get()}")
        // Only YouTube turning the requests away counts: a video nobody may play says nothing about
        // the next one, and neither does a stand-in that lacks one exact stream.
        val turnedAway = reasons.any { r -> listOf("LOGIN_REQUIRED", "HTTP ", "refused").any { it in r } }
        if (turnedAway && avoid == null && ++misses >= MISSES_TO_PAUSE) {
            offUntil = System.currentTimeMillis() + PAUSE_MS
            misses = 0
            Log.i(TAG, "missed $MISSES_TO_PAUSE in a row: yt-dlp only for 30 minutes")
        }
        return null
    }

    /** A playable answer, but of low quality: used when no other app has better. */
    private class Poor(val result: Yt.Result, val worth: Int)

    /** A [Yt.Result] (or [Poor]), or a String saying why not. */
    private fun fetch(id: String, c: Client, visitorData: String?, itag: Int): Any {
        val t0 = System.currentTimeMillis()
        val client = JSONObject()
            .put("clientName", c.name)
            .put("clientVersion", c.version)
            .put("userAgent", c.ua)
            .put("hl", "en")
            .put("gl", "US")
        visitorData?.let { client.put("visitorData", it) }
        c.extra.forEach { (k, v) -> client.put(k, v) }
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val conn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", c.ua)
            setRequestProperty("X-YouTube-Client-Name", c.id.toString())
            setRequestProperty("X-YouTube-Client-Version", c.version)
            setRequestProperty("Origin", "https://www.youtube.com")
            visitorData?.let { setRequestProperty("X-Goog-Visitor-Id", it) }
        }
        val o = try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) return "HTTP ${conn.responseCode}"
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally { conn.disconnect() }

        val ps = o.optJSONObject("playabilityStatus")
        val status = ps?.optString("status")
        if (status != "OK") return "$status ${ps?.optString("reason").orEmpty()}".trim()
        val formats = o.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats") ?: return "no formats"
        val all = AudioPick.audio(formats)
        val audio = all.filter { it.optString("url").startsWith("https://") }
        if (audio.isEmpty()) return if (all.isNotEmpty()) "audio needs deciphering" else "no audio formats"
        val f = if (itag != 0) audio.firstOrNull { it.optInt("itag") == itag } ?: return "no itag $itag"
        else AudioPick.best(audio) ?: return "only evened-out copies"
        val url = f.getString("url")
        val code = opens(url, c.ua, f.optString("contentLength").toLongOrNull() ?: 0L)
        if (code != 200 && code != 206) return "link refused ($code)"

        val details = o.optJSONObject("videoDetails")
        return Yt.Result(
            url = url,
            headers = mapOf("User-Agent" to c.ua),
            videoId = id,
            title = details?.optString("title").orEmpty(),
            channel = details?.optString("author").orEmpty(),
            durationSec = details?.optString("lengthSeconds")?.toIntOrNull() ?: 0,
            quality = AudioPick.label(f),
            ytMs = System.currentTimeMillis() - t0,
            path = "fast",
        ).also { if (itag == 0 && AudioPick.worth(f) < AudioPick.POOR_KBPS) return Poor(it, AudioPick.worth(f)) }
    }

    /**
     * Two bytes from past the first megabyte (or the end of a shorter song): a link YouTube refuses
     * fails here, not mid-song. Some links serve only the start, so the start would prove little.
     */
    private fun opens(url: String, ua: String, length: Long): Int {
        val at = if (length > 2) minOf(length - 2, 2L * 1024 * 1024) else 0L
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 5_000
            setRequestProperty("User-Agent", ua)
            setRequestProperty("Range", "bytes=$at-${at + 1}")
        }
        return try { c.responseCode } catch (e: Exception) { -1 } finally { c.disconnect() }
    }
}
