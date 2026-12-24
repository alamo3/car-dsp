package dev.alamo3.cabineq.yt

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Works out the two values YouTube's web player computes for a stream link ("sig" and "n"), by
 * running the relevant part of that player's own script. yt-dlp's solver (assets/solver, see its
 * licence there) finds the functions; a hidden web view runs them.
 *
 * The page is cut off from everything: it has its own made-up address, so no cookies, and every
 * request it makes is answered here from three files or refused.
 */
object JsSolver {
    private const val HOME = "https://solver.invalid/"
    private val main = Handler(Looper.getMainLooper())
    private val calls = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val ids = AtomicInteger()
    private var web: WebView? = null                       // main thread only
    private var loaded: CompletableFuture<Unit>? = null    // main thread only

    fun playerFile(context: Context, id: String) = File(context.cacheDir, "player-$id.js")
    private fun preparedFile(context: Context, id: String) = File(context.cacheDir, "prepared-$id.js")
    fun isPrepared(context: Context, id: String) = preparedFile(context, id).exists()

    /** challenge -> answer for each of [sig] and [n], with the player script [player]. Not on the main thread. */
    fun solve(context: Context, player: String, sig: List<String>, n: List<String>, timeoutMs: Long = 40_000): Pair<Map<String, String>, Map<String, String>> {
        require(player.all { it.isLetterOrDigit() })
        val app = context.applicationContext
        val call = ids.incrementAndGet()
        val answer = CompletableFuture<String>()
        calls[call] = answer
        val requests = JSONArray()
            .put(JSONObject().put("type", "sig").put("challenges", JSONArray(sig)))
            .put(JSONObject().put("type", "n").put("challenges", JSONArray(n)))
        try {
            main.post {
                runCatching {
                    page(app).thenRun { web?.evaluateJavascript("solve($call, \"$player\", $requests); 0", null) }
                }.onFailure { answer.completeExceptionally(it) }
            }
            val out = JSONArray(answer.get(timeoutMs, TimeUnit.MILLISECONDS))
            return read(out.getJSONObject(0), "signature") to read(out.getJSONObject(1), "n")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw IllegalStateException("could not run YouTube's script: ${e.cause?.message}")
        } catch (e: java.util.concurrent.TimeoutException) {
            throw IllegalStateException("YouTube's script took too long")
        } finally {
            calls.remove(call)
        }
    }

    internal fun read(o: JSONObject, what: String): Map<String, String> {
        if (o.optString("type") != "result") throw IllegalStateException("$what not solved: ${o.optString("error").lineSequence().first().take(160)}")
        val data = o.getJSONObject("data")
        return data.keys().asSequence().associateWith { data.getString(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun page(app: Context): CompletableFuture<Unit> {
        loaded?.let { return it }
        val ready = CompletableFuture<Unit>()
        loaded = ready
        val w = WebView(app)
        web = w
        w.settings.javaScriptEnabled = true
        w.settings.allowFileAccess = false
        w.settings.allowContentAccess = false
        w.addJavascriptInterface(Bridge(app), "Bridge")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse = serve(app, request)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun onPageFinished(view: WebView, url: String) { ready.complete(Unit) }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                calls.values.forEach { it.completeExceptionally(IllegalStateException("the web view was closed")) }
                view.destroy()
                web = null
                loaded = null
                return true
            }
        }
        w.loadUrl(HOME + "index.html")
        return ready
    }

    private fun serve(app: Context, request: WebResourceRequest): WebResourceResponse {
        val u = request.url
        val id = u.getQueryParameter("id").orEmpty().filter { it.isLetterOrDigit() }
        val body = if (u.host != "solver.invalid") null else runCatching {
            when (u.path) {
                "/index.html", "/lib.min.js", "/core.min.js" -> app.assets.open("solver" + u.path)
                "/player.js" -> playerFile(app, id).inputStream()
                "/prepared.js" -> preparedFile(app, id).inputStream()
                else -> null
            }
        }.getOrNull()
        val type = if (u.path == "/index.html") "text/html" else "text/javascript"
        return if (body != null) WebResourceResponse(type, "utf-8", body)
        else WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    private class Bridge(private val app: Context) {
        @JavascriptInterface fun done(call: Int, json: String) { calls[call]?.complete(json) }
        @JavascriptInterface fun failed(call: Int, why: String) { calls[call]?.completeExceptionally(IllegalStateException(why)) }
        /** The few functions that matter, cut out of the player: the next start skips that work. */
        @JavascriptInterface fun prepared(player: String, code: String) {
            if (!player.all { it.isLetterOrDigit() }) return
            runCatching {
                app.cacheDir.listFiles { f -> f.name.startsWith("prepared-") }?.forEach { it.delete() }
                val tmp = File(app.cacheDir, "tmp-$player.js")
                tmp.writeText(code)
                tmp.renameTo(preparedFile(app, player))
            }
        }
    }
}
