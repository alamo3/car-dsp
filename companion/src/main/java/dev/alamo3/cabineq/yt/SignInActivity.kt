package dev.alamo3.cabineq.yt

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Google's own sign-in page. What is typed goes to Google; this app only keeps the cookies Google
 * sets afterwards (see [Account]). The address is shown at the top, so it can be checked.
 */
class SignInActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val address = TextView(this).apply { textSize = 13f; setPadding(24, 16, 24, 16) }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)   // Google signs YouTube in across its sites
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !trusted(request.url)
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                address.text = android.net.Uri.parse(url).run { "$scheme://$host" }
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (android.net.Uri.parse(url).host == "music.youtube.com" && Account.signedIn()) {
                    CookieManager.getInstance().flush()
                    Premium.reset()
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(address)
            addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                insets
            }
        }
        setContentView(col)
        web.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=" +
            java.net.URLEncoder.encode("https://www.youtube.com/signin?action_handle_signin=true&app=desktop&next=" +
                java.net.URLEncoder.encode("https://music.youtube.com/", "UTF-8"), "UTF-8"))
    }

    private fun trusted(u: android.net.Uri): Boolean {
        val host = u.host ?: return false
        return u.scheme == "https" && (host == "google.com" || host.endsWith(".google.com") || host.endsWith(".google.ca") ||
            host == "youtube.com" || host.endsWith(".youtube.com"))
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
