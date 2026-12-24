package dev.alamo3.cabineq.yt

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The 256 kbps stream a Premium account gets, asked for as the YouTube Music website with the
 * signed-in account. Only the test on [MainActivity] uses this so far: CabinEQ's songs still come
 * from [FastPath] and yt-dlp, signed out.
 */
object Premium {
    private const val TAG = "CabinEQYt/Premium"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    /** The TV build of the player first: yt-dlp's choice, the one its solver reads best. */
    private val BUILDS = listOf("tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js")
    private const val KEEP_MS = 3 * 3600_000L

    /** What YouTube Music's page says about the session. */
    class Session(val loggedIn: Boolean, val version: String, val visitor: String?, val index: String, val channel: String?)
    private class Player(val id: String, val sts: Int)

    class Found(
        val result: Yt.Result,
        val premium: Boolean,
        /** Every audio stream the account was offered, best first. */
        val offered: String,
        /** Step -> milliseconds, in order. */
        val steps: List<Pair<String, Long>>,
    )

    @Volatile private var session: Pair<Long, Session>? = null
    @Volatile private var player: Pair<Long, Player>? = null

    /** Forget everything tied to the account (signed in or out). */
    fun reset() { session = null }

    fun find(context: Context, id: String): Found {
        val cookies = Account.cookies() ?: throw IllegalStateException("not signed in")
        val sid = Account.sid(cookies) ?: throw IllegalStateException("not signed in")
        val steps = ArrayList<Pair<String, Long>>()
        fun <T> step(name: String, work: () -> T): T {
            val t = System.currentTimeMillis()
            return work().also { steps += name to System.currentTimeMillis() - t }
        }
        val now = System.currentTimeMillis()
        val s = session?.takeIf { now - it.first < KEEP_MS }?.second
            ?: step("account") { readSession(page(cookies)) }.also { if (it.loggedIn) session = now to it }
        if (!s.loggedIn) throw IllegalStateException("Google no longer accepts this sign-in; sign out and in again")
        val p = player?.takeIf { now - it.first < KEEP_MS && JsSolver.isPrepared(context, it.second.id) }?.second
            ?: step("player script") { loadPlayer(context) }.also { player = now to it }

        val answer = step("streams") { ask(id, s, p, cookies, sid) }
        val status = answer.optJSONObject("playabilityStatus")
        if (status?.optString("status") != "OK") {
            throw IllegalStateException("YouTube said: ${status?.optString("status")} ${status?.optString("reason").orEmpty()}".trim())
        }
        val formats = answer.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            ?: throw IllegalStateException("YouTube listed no streams")
        val all = AudioPick.audio(formats)
        val offered = all.sortedByDescending { AudioPick.kbps(it) }.joinToString(", ") {
            "${it.optInt("itag")} ${if (AudioPick.isOpus(it)) "Opus" else "AAC"} ${AudioPick.kbps(it)}" + if (it.optBoolean("isDrc")) " (evened out)" else ""
        }
        val open = all.filter { it.has("url") || it.has("signatureCipher") || it.has("cipher") }
        if (open.isEmpty()) throw IllegalStateException("YouTube gave no direct links. Listed: $offered")
        val premium = open.filter { it.optInt("itag") in AudioPick.PREMIUM }
        val f = AudioPick.best(premium) ?: AudioPick.best(open) ?: throw IllegalStateException("no usable stream. Listed: $offered")

        val link = Link.of(f)
        val url = step("unlock") {
            val (sig, n) = JsSolver.solve(context, p.id, listOfNotNull(link.sig), listOfNotNull(link.n))
            link.unlocked(link.sig?.let { sig.getValue(it) }, link.n?.let { n.getValue(it) })
        }
        val headers = mapOf("User-Agent" to UA)
        step("first 1 MB") { firstPiece(url, headers) }

        val details = answer.optJSONObject("videoDetails")
        Log.i(TAG, "$id: itag ${f.optInt("itag")} of [$offered], ${steps.joinToString { "${it.first} ${it.second} ms" }}")
        return Found(
            Yt.Result(
                url = url, headers = headers, videoId = id,
                title = details?.optString("title").orEmpty(), channel = details?.optString("author").orEmpty(),
                durationSec = details?.optString("lengthSeconds")?.toIntOrNull() ?: 0,
                quality = AudioPick.label(f), ytMs = steps.sumOf { it.second }, path = "premium",
            ),
            premium = premium.isNotEmpty(), offered = offered, steps = steps,
        )
    }

    /** A stream link as the website gets it: the address, and the two values to work out. */
    class Link(private val url: String, val sig: String?, private val sigName: String, val n: String?) {
        fun unlocked(sigAnswer: String?, nAnswer: String?): String {
            var out = url
            if (n != null && nAnswer != null) out = out.replace(N, "$1${enc(nAnswer)}")
            if (sigAnswer != null) out += "&$sigName=${enc(sigAnswer)}"
            return out
        }

        companion object {
            private val N = Regex("([?&]n=)[^&]*")
            private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
            private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")

            fun of(f: JSONObject): Link {
                val cipher = f.optString("signatureCipher").ifBlank { f.optString("cipher") }
                val parts = cipher.split('&').filter { '=' in it }.associate { it.substringBefore('=') to dec(it.substringAfter('=')) }
                val url = parts["url"] ?: f.optString("url")
                val n = N.find(url)?.value?.substringAfter('=')?.let(::dec)?.takeIf { it.isNotBlank() }
                return Link(url, parts["s"], parts["sp"] ?: "signature", n)
            }
        }
    }

    fun readSession(html: String): Session {
        fun value(name: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        return Session(
            loggedIn = Regex("\"LOGGED_IN\"\\s*:\\s*true").containsMatchIn(html),
            version = value("INNERTUBE_CLIENT_VERSION") ?: "1.20260707.12.00",
            visitor = value("VISITOR_DATA")?.replace("\\u003d", "=")?.replace("%3D", "="),
            index = value("SESSION_INDEX") ?: "0",
            channel = value("DELEGATED_SESSION_ID"),
        )
    }

    private fun page(cookies: String): String {
        val c = open("${Account.MUSIC}/").apply { setRequestProperty("Cookie", cookies) }
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("YouTube Music's page: HTTP ${c.responseCode}")
            Account.keep(setCookies(c))
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun setCookies(c: HttpURLConnection): List<String>? =
        c.headerFields.entries.firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }?.value

    private fun loadPlayer(context: Context): Player {
        val api = text("https://www.youtube.com/iframe_api")
        val id = Regex("player\\\\?/([0-9a-fA-F]{8})\\\\?/").find(api)?.groupValues?.get(1)
            ?: throw IllegalStateException("YouTube's player version was not found")
        var last: Exception? = null
        for (build in BUILDS) try {
            val file = JsSolver.playerFile(context, id)
            val code = if (file.exists()) file.readText() else text("https://www.youtube.com/s/player/$id/$build").also { js ->
                context.cacheDir.listFiles { f -> f.name.startsWith("player-") }?.forEach { it.delete() }
                file.writeText(js)
            }
            val sts = Regex("(?:signatureTimestamp|sts)\\s*:\\s*(\\d{5})").find(code)?.groupValues?.get(1)?.toIntOrNull()
                ?: throw IllegalStateException("no version stamp in YouTube's player")
            // Solve once now: a build the solver cannot read makes way for the other one.
            try { JsSolver.solve(context, id, emptyList(), listOf("abcdefghijklmnop")) } catch (e: Exception) {
                file.delete()
                throw e
            }
            return Player(id, sts)
        } catch (e: Exception) {
            Log.w(TAG, "player $id, $build: ${e.message}")
            last = e
        }
        throw last ?: IllegalStateException("no player")
    }

    private fun ask(id: String, s: Session, p: Player, cookies: String, sid: String): JSONObject {
        val client = JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", s.version)
            .put("userAgent", UA).put("hl", "en")
        s.visitor?.let { client.put("visitorData", it) }
        val user = JSONObject()
        s.channel?.let { user.put("onBehalfOfUser", it) }
        val body = JSONObject()
            .put("context", JSONObject().put("client", client).put("user", user))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject()
                .put("html5Preference", "HTML5_PREF_WANTS")
                .put("signatureTimestamp", p.sts)))
        val c = open("${Account.MUSIC}/youtubei/v1/player?prettyPrint=false").apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Origin", Account.MUSIC)
            setRequestProperty("X-Origin", Account.MUSIC)
            setRequestProperty("Referer", "${Account.MUSIC}/")
            setRequestProperty("X-YouTube-Client-Name", "67")
            setRequestProperty("X-YouTube-Client-Version", s.version)
            setRequestProperty("X-Goog-AuthUser", s.index)
            s.channel?.let { setRequestProperty("X-Goog-PageId", it) }
            s.visitor?.let { setRequestProperty("X-Goog-Visitor-Id", it) }
            setRequestProperty("Authorization", Account.authorization(sid))
            setRequestProperty("Cookie", cookies)
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode == 401 || c.responseCode == 403) reset()
            if (c.responseCode !in 200..299) throw IllegalStateException("YouTube refused the signed-in request (HTTP ${c.responseCode})")
            Account.keep(setCookies(c))
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    /** The first megabyte and two bytes past it: some links serve the start and then refuse. */
    private fun firstPiece(url: String, headers: Map<String, String>) {
        for (range in listOf("bytes=0-1048575", "bytes=1048576-1048577")) {
            val c = open(url).apply {
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                setRequestProperty("Range", range)
            }
            try {
                if (c.responseCode !in 200..299) throw IllegalStateException("YouTube refused the Premium link (HTTP ${c.responseCode} at $range)")
                c.inputStream.use { i -> val b = ByteArray(65536); while (i.read(b) >= 0) Unit }
            } finally { c.disconnect() }
        }
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8_000
        readTimeout = 15_000
        setRequestProperty("User-Agent", UA)
    }

    private fun text(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode} for YouTube's player")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
