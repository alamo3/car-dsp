package dev.alamo3.cabineq.yt

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Status and a manual test. CabinEQ never opens this; it talks to [ResolveService]. */
class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        status = TextView(this).apply { textSize = 15f }
        col.addView(TextView(this).apply {
            text = "CabinEQ YouTube companion\n\nCabinEQ asks this app for songs; nothing to do here. " +
                "Below: the state of yt-dlp, and a test search."
            textSize = 15f
        })
        col.addView(status)
        col.addView(Button(this).apply {
            text = "Check for an app update"
            setOnClickListener {
                if (!packageManager.canRequestPackageInstalls()) {
                    // One-time: Android has to allow this app to install its own updates.
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:$packageName")))
                } else run("Checking GitHub…") { SelfUpdate.check(this@MainActivity, manual = true) }
            }
        })
        col.addView(Button(this).apply {
            text = "Update yt-dlp now"
            setOnClickListener { run("Updating yt-dlp…") { Yt.update(this@MainActivity) } }
        })
        val query = EditText(this).apply { hint = "Artist - Title" }
        col.addView(query)
        col.addView(Button(this).apply {
            text = "Test"
            setOnClickListener {
                val q = query.text.toString()
                val artist = q.substringBefore(" - ", "").trim().ifBlank { null }
                val title = q.substringAfter(" - ").trim()
                run("Searching…") {
                    val t0 = System.currentTimeMillis()
                    val r = Yt.resolve(this@MainActivity, title, artist, null)
                    "${r.title}\n${r.channel} · ${r.durationSec} s · ${r.quality}\nin ${System.currentTimeMillis() - t0} ms"
                }
            }
        })
        addPremiumTest(col, query)
        val root = ScrollView(this).apply { addView(col) }
        // Edge to edge (target 35): keep the content clear of the status and navigation bars.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // For "update ready, tap to install" when Android wants a confirmation.
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        showStatus(null)
    }

    // ---------------------------------------------------------------- Premium test

    private var player: android.media.MediaPlayer? = null
    private var normal: Yt.Result? = null
    private var premium: Yt.Result? = null
    private lateinit var account: Button
    private lateinit var report: TextView

    private fun addPremiumTest(col: LinearLayout, query: EditText) {
        col.addView(TextView(this).apply {
            text = "\nPremium test (experimental)\n\nSign in to see whether your account's 256 kbps streams " +
                "work here. CabinEQ does not use the account yet. The sign-in stays on this phone and goes " +
                "only to Google. YouTube does not allow apps like this one, so there is some risk to the account."
            textSize = 15f
        })
        account = Button(this).apply {
            setOnClickListener {
                if (Account.signedIn()) Account.signOut { Premium.reset(); showAccount() }
                else startActivity(android.content.Intent(this@MainActivity, SignInActivity::class.java))
            }
        }
        col.addView(account)
        col.addView(Button(this).apply {
            text = "Test Premium with the song above"
            setOnClickListener {
                val q = query.text.toString().ifBlank { "Avicii - Wake Me Up" }
                isEnabled = false
                report.text = "Testing… the first time takes longest."
                Thread {
                    val text = runCatching { premiumTest(q) }.getOrElse { "Failed: ${it.message}" }
                    runOnUiThread { isEnabled = true; report.text = text }
                }.start()
            }
        })
        report = TextView(this).apply { textSize = 14f; setTextIsSelectable(true) }
        col.addView(report)
        col.addView(LinearLayout(this).apply {
            addView(Button(this@MainActivity).apply { text = "Play normal"; setOnClickListener { play(normal, "normal") } })
            addView(Button(this@MainActivity).apply { text = "Play Premium"; setOnClickListener { play(premium, "Premium") } })
            addView(Button(this@MainActivity).apply { text = "Stop"; setOnClickListener { stop() } })
        })
        col.addView(Button(this).apply {
            text = "Copy result"
            setOnClickListener {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Premium test", report.text))
            }
        })
    }

    private fun showAccount() {
        account.text = if (Account.signedIn()) "Sign out of Google" else "Sign in to Google"
    }

    /** Asks for one song both ways, the account's twice: the first run sets things up. */
    private fun premiumTest(q: String): String {
        normal = null; premium = null
        val id = Yt.videoFor(this, q.substringAfter(" - ").trim(), q.substringBefore(" - ", "").trim().ifBlank { null })
        val out = StringBuilder()
        val t0 = System.currentTimeMillis()
        runCatching { Yt.resolve(this, q, null, null, videoId = id) }
            .onSuccess { normal = it; out.append("${it.title} (${it.channel})\n\nNormal: ${it.quality}, ${System.currentTimeMillis() - t0} ms (${it.path})\n") }
            .onFailure { out.append("Normal: failed, ${it.message?.take(200)}\n") }
        for (run in 1..2) {
            val r = runCatching { Premium.find(this, id) }
            r.onSuccess { f ->
                premium = f.result
                if (run == 1) out.append("\nSigned in: ${f.result.quality}" +
                    (if (f.premium) "" else " — NOT a Premium stream") + "\nOffered: ${f.offered}\n")
                out.append(if (run == 1) "First time: " else "Again: ")
                out.append("${f.steps.sumOf { it.second }} ms (${f.steps.joinToString { "${it.first} ${it.second}" }})\n")
            }.onFailure { out.append("\nSigned in: failed, ${it.message?.take(300)}\n") }
            if (r.isFailure) break
        }
        return out.toString()
    }

    private fun play(r: Yt.Result?, name: String) {
        stop()
        if (r == null) { report.append("\nNothing to play for $name: run the test first."); return }
        val t0 = System.currentTimeMillis()
        player = android.media.MediaPlayer().apply {
            setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setOnPreparedListener { it.start(); report.append("\n$name: playing after ${System.currentTimeMillis() - t0} ms") }
            setOnErrorListener { _, what, extra -> report.append("\n$name: player error $what/$extra"); true }
            runCatching {
                setDataSource(this@MainActivity, android.net.Uri.parse(r.url), r.headers)
                prepareAsync()
            }.onFailure { report.append("\n$name: ${it.javaClass.simpleName}") }
        }
    }

    private fun stop() { player?.release(); player = null }

    override fun onResume() { super.onResume(); showAccount() }
    override fun onDestroy() { stop(); super.onDestroy() }

    private fun showStatus(extra: String?) {
        val prefs = getSharedPreferences("yt", Context.MODE_PRIVATE)
        status.text = buildString {
            append(Yt.initError?.let { "yt-dlp failed to start: $it" } ?: "yt-dlp: installed")
            prefs.getString("updateText", null)?.let { append("\nLast update: $it") }
            append("\nApp version: ${packageManager.getPackageInfo(packageName, 0).versionName}")
            SelfUpdate.lastResult?.let { append(" — $it") }
            if (!packageManager.canRequestPackageInstalls()) append("\nTap \"Check for an app update\" once to allow automatic updates.")
            extra?.let { append("\n\n$it") }
        }
    }

    private fun run(busy: String, work: () -> String) {
        showStatus(busy)
        Thread {
            val text = runCatching(work).getOrElse { "Failed: ${it.message}" }
            runOnUiThread { showStatus(text) }
        }.start()
    }
}
