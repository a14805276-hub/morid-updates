package com.deniscerri.ytdl.ui.browser

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * Morid: a simple in-app browser for other sites (Facebook, Instagram, TikTok, ...).
 * The "download" button sends the page that is open now to the app's normal download sheet.
 */
class MoridBrowserActivity : AppCompatActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        com.deniscerri.ytdl.util.ThemeUtil.updateTheme(this)
        super.onCreate(savedInstanceState)
        val startUrl = intent.getStringExtra(EXTRA_URL) ?: "https://www.google.com"
        val siteName = intent.getStringExtra(EXTRA_NAME) ?: ""

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            title = siteName
            setNavigationIcon(com.deniscerri.ytdl.R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        val progress = LinearProgressIndicator(this).apply { isIndeterminate = false; max = 100 }
        val frame = FrameLayout(this)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // Morid security: no access to the phone's files from web pages, and only web addresses open here
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "http" && scheme != "https"
                }
                override fun onPageFinished(view: WebView?, url: String?) { toolbar.subtitle = url }
                // a heavy page that crashes the web engine closes this screen instead of the whole app
                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    finish()
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progress.progress = newProgress
                    progress.visibility = if (newProgress >= 100) android.view.View.GONE else android.view.View.VISIBLE
                }
            }
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        val dp = resources.displayMetrics.density
        // Morid: two clear actions at the bottom: download the video on this page, or save the page as a PDF
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = (12 * dp).toInt()
            setPadding(p, p / 2, p, p)
        }
        val dlBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "הורד סרטון מהדף"
            setIconResource(com.deniscerri.ytdl.R.drawable.ic_down)
            cornerRadius = (14 * dp).toInt()
            setOnClickListener { sendToDownload(web.url) }
        }
        val pdfBtn = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "שמור כ־PDF"
            cornerRadius = (14 * dp).toInt()
            setOnClickListener { savePageAsPdf() }
        }
        val h = (56 * dp).toInt()
        bar.addView(dlBtn, LinearLayout.LayoutParams(0, h, 1f).apply { marginEnd = (8 * dp).toInt() })
        bar.addView(pdfBtn, LinearLayout.LayoutParams(0, h, 1f))
        frame.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        root.fitsSystemWindows = true

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
        web.loadUrl(startUrl)
    }

    private fun sendToDownload(url: String?) {
        if (url.isNullOrBlank()) return
        val i = Intent(Intent.ACTION_SEND).apply {
            setClassName(packageName, "com.deniscerri.ytdl.receiver.ShareActivity")
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(i)
    }

    /** Uses Android's own print service, which saves the whole page (all of it, not just the screen) as a PDF. */
    private fun savePageAsPdf() {
        val pm = getSystemService(android.content.Context.PRINT_SERVICE) as android.print.PrintManager
        val name = (web.title ?: "page").replace(Regex("[\\\\/:*?\"<>|]"), " ").take(60).ifBlank { "page" }
        val adapter = web.createPrintDocumentAdapter(name)
        val attrs = android.print.PrintAttributes.Builder()
            .setMediaSize(android.print.PrintAttributes.MediaSize.ISO_A4)
            .setColorMode(android.print.PrintAttributes.COLOR_MODE_COLOR)
            .build()
        pm.print(name, adapter, attrs)
        android.widget.Toast.makeText(this, "בחר \"שמירה כ־PDF\" למעלה ולחץ על סמל ה־PDF", android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "morid_url"
        const val EXTRA_NAME = "morid_name"
    }
}
