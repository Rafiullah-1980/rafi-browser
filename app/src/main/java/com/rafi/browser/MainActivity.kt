package com.rafi.browser

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Patterns
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.addCallback

class MainActivity : ComponentActivity() {
    private val homeUrl = "https://www.google.com"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val web = findViewById<WebView>(R.id.web)
        val bar = findViewById<EditText>(R.id.urlBar)
        val progress = findViewById<ProgressBar>(R.id.progress)

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                bar.setText(url)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, value: Int) {
                progress.progress = value
                progress.visibility = if (value < 100) View.VISIBLE else View.INVISIBLE
            }
        }

        bar.setOnEditorActionListener { _, _, _ ->
            web.loadUrl(toUrl(bar.text.toString().trim()))
            web.requestFocus()
            true
        }
        findViewById<Button>(R.id.back).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<Button>(R.id.forward).setOnClickListener { if (web.canGoForward()) web.goForward() }
        findViewById<Button>(R.id.reload).setOnClickListener { web.reload() }
        findViewById<Button>(R.id.home).setOnClickListener { web.loadUrl(homeUrl) }
        onBackPressedDispatcher.addCallback(this) {
            if (web.canGoBack()) web.goBack() else finish()
        }
        web.loadUrl(homeUrl)
    }

    private fun toUrl(text: String): String = when {
        text.startsWith("http://") || text.startsWith("https://") -> text
        Patterns.WEB_URL.matcher(text).matches() -> "https://$text"
        else -> "https://www.google.com/search?q=" + Uri.encode(text)
    }
}
