package com.rafi.browser

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.util.Patterns
import android.view.View
import android.webkit.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.*
import java.io.File

class MainActivity : ComponentActivity() {
    companion object { private var torLogFresh = false; private var torProc: java.lang.Process? = null }
    private val torLog by lazy { File(filesDir, "tor.log") }
    private val handler = Handler(Looper.getMainLooper())
    private var tor = false
    private val homeUrl get() = if (tor) "https://check.torproject.org" else "https://www.google.com"
    private val tabs = mutableListOf<WebView>()
    private var current = 0
    private val web get() = tabs[current]
    private val desktop = mutableSetOf<WebView>()
    private lateinit var holder: FrameLayout
    private lateinit var bar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var tabButton: Button
    private val prefs by lazy { getSharedPreferences("browser", MODE_PRIVATE) }
    private val extDir by lazy { File(filesDir, "ext").apply { mkdirs() } }

    private var pending: ByteArray? = null
    private val saver = registerForActivityResult(CreateDocument("*/*")) { uri ->
        val data = pending
        if (uri != null && data != null) try {
            contentResolver.openOutputStream(uri)!!.use { it.write(data) }
            toast("Saved")
        } catch (e: Exception) { toast("Save failed: ${e.message}") }
    }
    private val scriptPicker = registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null) try {
            addScript(contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
        } catch (e: Exception) { toast("Could not read file") }
    }
    private var upload: ValueCallback<Array<Uri>>? = null
    private val uploader = registerForActivityResult(StartActivityForResult()) { r ->
        upload?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        upload = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        holder = findViewById(R.id.holder)
        bar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        tabButton = findViewById(R.id.tabs)

        bar.setOnEditorActionListener { _, _, _ ->
            web.loadUrl(toUrl(bar.text.toString().trim()))
            web.requestFocus()
            true
        }
        click(R.id.back) { if (web.canGoBack()) web.goBack() }
        click(R.id.forward) { if (web.canGoForward()) web.goForward() }
        click(R.id.reload) { web.reload() }
        click(R.id.home) { web.loadUrl(homeUrl) }
        click(R.id.capture) { capture() }
        click(R.id.tabs) { showTabs() }
        findViewById<View>(R.id.menu).setOnClickListener { showMenu(it) }
        onBackPressedDispatcher.addCallback(this) {
            if (web.canGoBack()) web.goBack() else if (tabs.size > 1) closeTab(current) else finish()
        }

        // With Tor on, nothing loads until the proxy is in place.
        if (prefs.getBoolean("tor", false)) setTor(true) { restoreTabs() } else restoreTabs()
    }

    private fun restoreTabs() {
        val saved = JSONArray(prefs.getString("tabs", "[]"))
        val last = prefs.getInt("current", 0)
        for (i in 0 until saved.length()) newTab(saved.getString(i))
        if (tabs.isEmpty()) newTab(homeUrl) else select(last.coerceIn(0, tabs.size - 1))
    }

    // Uses the built-in Tor on port 9250. Until Tor is connected, pages fail; they do not go direct.
    private fun setTor(on: Boolean, done: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            toast("Update Android System WebView to use Tor. Nothing was loaded.")
            return
        }
        if (!on) { torProc?.destroy(); torProc = null }
        keepAlive(on)
        if (on) try {
            if (torProc?.let { runCatching { it.exitValue() }.isFailure } != true) {
                torLog.delete()
                val lib = applicationInfo.nativeLibraryDir
                val torrc = File(filesDir, "torrc")
                torrc.writeText("SOCKSPort 9250\nDataDirectory ${File(filesDir, "tordata").apply { mkdirs() }}\nLog notice file $torLog\n" +
                    "__OwningControllerProcess ${android.os.Process.myPid()}\n" + bridges() + prefs.getString("torrc", "") + "\n")
                val pb = ProcessBuilder("$lib/libTor.so", "-f", torrc.path, "--quiet")
                pb.environment()["LD_LIBRARY_PATH"] = lib
                torProc = pb.start()
            }
        } catch (e: Exception) { toast("Tor did not start: ${e.message}") }
        val ready = Runnable { tor = on; prefs.edit().putBoolean("tor", on).apply(); done(); if (on) watchTor(0, -1) }
        if (on) ProxyController.getInstance().setProxyOverride(
            ProxyConfig.Builder().addProxyRule("socks5://127.0.0.1:9250").build(), mainExecutorCompat, ready)
        else ProxyController.getInstance().clearProxyOverride(mainExecutorCompat, ready)
    }

    private val mainExecutorCompat = java.util.concurrent.Executor { Handler(Looper.getMainLooper()).post(it) }

    private fun torText() = if (torLog.exists()) torLog.readText().takeLast(20000) else "Tor has written no log."

    private fun keepAlive(on: Boolean) {
        val i = Intent(this, KeepAliveService::class.java)
        if (!on) { stopService(i); return }
        if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun bridges() = "UseBridges 1\nClientTransportPlugin obfs4 exec ${applicationInfo.nativeLibraryDir}/liblyrebird.so\n" +
        assets.open("bridges.txt").bufferedReader().readLines().filter { it.isNotBlank() }.joinToString("") { "Bridge $it\n" }

    // Shows connection progress, then reloads the page once Tor is ready.
    private fun watchTor(tries: Int, last: Int) {
        if (!tor || isDestroyed) return
        val p = Regex("Bootstrapped (\\d+)%").findAll(torText()).lastOrNull()?.groupValues?.get(1)?.toInt() ?: 0
        if (p == 100) { toast("Tor connected"); web.reload(); return }
        if (p / 25 != last / 25 || last < 0) toast("Tor connecting: $p%")
        if (tries >= 100) { showText("Tor not connected", torText(), "tor-log.txt"); return }
        handler.postDelayed({ watchTor(tries + 1, p) }, 3000)
    }

    // Tabs are closed on switching, so a page opened through Tor is never reloaded directly.
    private fun toggleTor() {
        tabs.forEach { holder.removeView(it); it.destroy() }
        tabs.clear(); desktop.clear(); current = 0
        setTor(!tor) { newTab(homeUrl); toast(if (tor) "Tor starting. Wait a minute or more, then tap Reload" else "Tor OFF") }
    }

    override fun onPause() {
        super.onPause()
        if (tabs.isEmpty()) return
        prefs.edit().putString("tabs", JSONArray(tabs.map { it.url ?: homeUrl }).toString())
            .putInt("current", current).apply()
    }

    private fun click(id: Int, f: () -> Unit) = findViewById<View>(id).setOnClickListener { f() }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun isWeb(url: String?) = url != null && (url.startsWith("http://") || url.startsWith("https://"))

    private fun newTab(url: String?): WebView {
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
        }
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (view === tabs.getOrNull(current)) bar.setText(url)
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (view === tabs.getOrNull(current)) bar.setText(url)
                if (!tor && !isReload && isWeb(url)) addHistory(url)
            }
            override fun onPageFinished(view: WebView, url: String) { applyStyle(view); runExtensions(view, url) }
        }
        w.settings.javaScriptEnabled = !prefs.getBoolean("nojs", false)
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, value: Int) {
                if (view !== tabs.getOrNull(current)) return
                progress.progress = value
                progress.visibility = if (value < 100) View.VISIBLE else View.INVISIBLE
            }
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, msg: Message): Boolean {
                if (!gesture) return false
                (msg.obj as WebView.WebViewTransport).webView = newTab(null)
                msg.sendToTarget()
                return true
            }
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                upload?.onReceiveValue(null)
                upload = cb
                return try { uploader.launch(p.createIntent()); true }
                catch (e: ActivityNotFoundException) { upload = null; false }
            }
        }
        w.setDownloadListener { url, agent, disposition, mime, _ ->
            if (!isWeb(url)) { toast("This download type is not supported"); return@setDownloadListener }
            // Android's download manager ignores the proxy and would reveal the real IP.
            if (tor) { toast("Downloads are blocked while Tor is on"); return@setDownloadListener }
            val req = DownloadManager.Request(Uri.parse(url))
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            req.addRequestHeader("User-Agent", agent)
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            val name = URLUtil.guessFileName(url, disposition, mime)
            try {
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                toast("Downloading $name")
            } catch (e: Exception) { toast("Download failed: ${e.message}") }
        }
        tabs.add(w)
        holder.addView(w)
        select(tabs.size - 1)
        if (url != null) w.loadUrl(url)
        return w
    }

    private fun select(i: Int) {
        current = i
        tabs.forEachIndexed { n, w -> w.visibility = if (n == i) View.VISIBLE else View.GONE }
        bar.setText(web.url ?: "")
        progress.visibility = View.INVISIBLE
        tabButton.text = tabs.size.toString()
    }

    private fun closeTab(i: Int) {
        val w = tabs.removeAt(i)
        holder.removeView(w)
        desktop.remove(w)
        w.destroy()
        if (i < current) current--
        if (tabs.isEmpty()) newTab(homeUrl) else select(current.coerceAtMost(tabs.size - 1))
    }

    private fun list(title: String, items: List<String>, pick: (Int) -> Unit): AlertDialog.Builder =
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _, i -> pick(i) }

    private fun showTabs() {
        val names = tabs.mapIndexed { i, w -> (if (i == current) "● " else "") + (w.title?.ifBlank { null } ?: w.url ?: "New tab") }
        list("Tabs", names) { select(it) }
            .setPositiveButton("New tab") { _, _ -> newTab(homeUrl) }
            .setNegativeButton("Close current") { _, _ -> closeTab(current) }.show()
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        listOf("New tab", "Save page", "Desktop view", "History", "Page source", "Run script", "Extensions", "Use Tor", "Tor log", "Open in Tor Browser", "Tor settings")
            .forEachIndexed { i, s -> menu.menu.add(0, i, i, s) }
        menu.menu.findItem(2).setCheckable(true).isChecked = web in desktop
        menu.menu.findItem(7).setCheckable(true).isChecked = tor
        listOf("Page colours", "Bookmark this page", "Bookmarks", "Save tabs as group", "Tab groups", "Block JavaScript", "Clear session")
            .forEachIndexed { i, t -> menu.menu.add(0, 20 + i, 20 + i, t) }
        menu.menu.findItem(25).setCheckable(true).isChecked = prefs.getBoolean("nojs", false)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                20 -> pageColours()
                21 -> { val o = stored("marks"); o.put(web.title ?: web.url ?: "page", web.url); keep("marks", o); toast("Bookmarked") }
                22 -> pick("Bookmarks", "marks") { v -> web.loadUrl(v.toString()) }
                23 -> input("Group name", "My group") { n ->
                    val o = stored("groups"); o.put(n, JSONArray(tabs.mapNotNull { t -> t.url })); keep("groups", o); toast("Group saved") }
                24 -> pick("Tab groups", "groups") { v -> val a = v as JSONArray; for (i in 0 until a.length()) newTab(a.getString(i)) }
                25 -> { val off = !prefs.getBoolean("nojs", false); prefs.edit().putBoolean("nojs", off).apply()
                    tabs.forEach { t -> t.settings.javaScriptEnabled = !off }; web.reload() }
                26 -> clearSession()
                0 -> newTab(homeUrl)
                1 -> savePage()
                2 -> toggleDesktop()
                3 -> showHistory()
                4 -> js("document.documentElement.outerHTML") { s -> showText("Page source", s, "page-source.txt") }
                5 -> input("Run script on this page", "document.title") { code -> js(code) { r -> showText("Result", r, "result.txt") } }
                6 -> showExtensions()
                7 -> toggleTor()
                10 -> {
                    val box = android.widget.EditText(this).apply { setText(prefs.getString("torrc", "")); minLines = 4 }
                    android.app.AlertDialog.Builder(this).setTitle("Extra Tor settings").setView(box)
                        .setPositiveButton("Save") { _, _ ->
                            prefs.edit().putString("torrc", box.text.toString()).apply()
                            toast("Saved. Force stop the app, then reopen.")
                        }.setNegativeButton("Cancel", null).show()
                }
                9 -> try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(web.url)).setPackage("org.torproject.torbrowser"))
                } catch (e: Exception) { toast("Install Tor Browser first") }
                8 -> showText("Tor log", torText(), "tor-log.txt")
            }
            true
        }
        menu.show()
    }

    private fun toggleDesktop() {
        val on = desktop.add(web)
        if (!on) desktop.remove(web)
        web.settings.userAgentString = if (on)
            WebSettings.getDefaultUserAgent(this).replace(Regex("\\(.*?\\)"), "(X11; Linux x86_64)")
                .replace("Mobile ", "").replace("Version/4.0 ", "")
        else null
        web.settings.useWideViewPort = on
        web.settings.loadWithOverviewMode = on
        web.reload()
    }

    private fun savePage() {
        val tmp = File(cacheDir, "page.mht")
        val name = (web.title ?: "page").replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60)
        web.saveWebArchive(tmp.path, false) { path ->
            if (path == null) toast("Could not save this page")
            else { pending = tmp.readBytes(); saver.launch("$name.mht") }
        }
    }

    private fun addHistory(url: String) {
        val old = JSONArray(prefs.getString("history", "[]"))
        if (old.length() > 0 && old.getString(0) == url) return
        val new = JSONArray().put(url)
        for (i in 0 until minOf(old.length(), 499)) new.put(old.getString(i))
        prefs.edit().putString("history", new.toString()).apply()
    }

    private fun showHistory() {
        val h = JSONArray(prefs.getString("history", "[]"))
        val items = List(h.length()) { h.getString(it) }
        list("History", items) { web.loadUrl(items[it]) }
            .setPositiveButton("Close", null)
            .setNegativeButton("Clear") { _, _ -> prefs.edit().remove("history").apply() }.show()
    }

    private fun js(code: String, done: (String) -> Unit) {
        web.evaluateJavascript(code) { raw ->
            done(if (raw == null) "" else JSONTokener(raw).nextValue().toString())
        }
    }

    private fun capture() {
        if (!isWeb(web.url)) { toast("Open a web page first"); return }
        val script = assets.open("capture.js").bufferedReader().use { it.readText() }
        js("(function(){$script\nreturn capture();})()") { s -> showText("Capture", s, "capture.txt") }
    }

    private fun showText(title: String, text: String, file: String) {
        val view = TextView(this).apply {
            this.text = if (text.length > 30000) text.take(30000) + "\n… (Save for full text)" else text
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(32, 16, 32, 16)
        }
        AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Save") { _, _ -> pending = text.toByteArray(); saver.launch(file) }
            .setNeutralButton("Copy") { _, _ ->
                try {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText(title, text))
                } catch (e: Exception) { toast("Too large to copy, use Save") }
            }
            .setNegativeButton("Close", null).show()
    }

    private fun input(title: String, hint: String, done: (String) -> Unit) {
        val box = EditText(this).apply { this.hint = hint; minLines = 4 }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> done(box.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun stored(key: String) = org.json.JSONObject(prefs.getString(key, "{}") ?: "{}")
    private fun keep(key: String, o: org.json.JSONObject) = prefs.edit().putString(key, o.toString()).apply()

    // Tap a name to open it or delete it.
    private fun pick(title: String, key: String, open: (Any) -> Unit) {
        val o = stored(key)
        val names = o.keys().asSequence().toList().sorted()
        list(title, names) { i ->
            AlertDialog.Builder(this).setTitle(names[i])
                .setPositiveButton("Open") { _, _ -> open(o.get(names[i])) }
                .setNegativeButton("Delete") { _, _ -> o.remove(names[i]); keep(key, o) }.show()
        }.setNegativeButton("Close", null).show()
    }

    private fun pageColours() {
        val names = listOf("Normal", "Dark", "Sepia")
        list("Page colours", names) { i -> prefs.edit().putString("colour", names[i]).apply(); web.reload() }.show()
    }

    private fun applyStyle(view: WebView) {
        val css = when (prefs.getString("colour", "Normal")) {
            "Dark" -> "html{filter:invert(1) hue-rotate(180deg);background:#fff}img,video{filter:invert(1) hue-rotate(180deg)}"
            "Sepia" -> "html{filter:sepia(.6)}"
            else -> return
        }
        view.evaluateJavascript("(function(){var s=document.createElement('style');s.textContent='$css';document.documentElement.appendChild(s)})()", null)
    }

    // Removes tabs, cookies, cache and site data. Bookmarks, groups and history stay.
    private fun clearSession() {
        android.webkit.CookieManager.getInstance().removeAllCookies(null)
        android.webkit.WebStorage.getInstance().deleteAllData()
        web.clearCache(true)
        tabs.forEach { holder.removeView(it); it.destroy() }
        tabs.clear(); desktop.clear(); current = 0
        newTab(homeUrl); toast("Session cleared")
    }

    // ---- Extensions (user scripts) ----
    private fun meta(code: String, key: String) =
        Regex("//\\s*@$key\\s+(.+)").findAll(code).map { it.groupValues[1].trim() }.toList()

    private fun addScript(code: String) {
        if (meta(code, "match").isEmpty()) { toast("Add a line like: // @match https://example.com/*"); return }
        val name = (meta(code, "name").firstOrNull() ?: "script").replace(Regex("[^\\w -]"), "_").take(40)
        File(extDir, "$name.js").writeText(code)
        File(extDir, "$name.off").delete()
        toast("Added $name. Reload the page.")
    }

    private fun showExtensions() {
        val files = extDir.listFiles()?.sortedBy { it.name } ?: emptyList()
        val names = files.map { (if (it.extension == "js") "ON   " else "OFF  ") + it.nameWithoutExtension }
        list("Extensions", names) { i ->
            val f = files[i]
            AlertDialog.Builder(this).setTitle(f.nameWithoutExtension)
                .setPositiveButton("On / Off") { _, _ ->
                    f.renameTo(File(extDir, f.nameWithoutExtension + if (f.extension == "js") ".off" else ".js"))
                }
                .setNeutralButton("View code") { _, _ -> showText(f.name, f.readText(), f.nameWithoutExtension + ".js") }
                .setNegativeButton("Delete") { _, _ -> f.delete() }.show()
        }
            .setPositiveButton("Import file") { _, _ -> scriptPicker.launch(arrayOf("*/*")) }
            .setNeutralButton("Paste code") { _, _ -> input("New script", "// @name My script\n// @match https://example.com/*") { addScript(it) } }
            .setNegativeButton("Close", null).show()
    }

    private fun glob(p: String, s: String) =
        Regex(p.split("*").joinToString(".*") { Regex.escape(it) }).matches(s)

    // Scheme, host and path are checked separately so a * in the host cannot match another site.
    private fun matches(pattern: String, url: String): Boolean {
        val m = Regex("(\\*|https?)://([^/]+)(/.*)").matchEntire(pattern) ?: return false
        val (scheme, host, path) = m.destructured
        val u = Uri.parse(url)
        val h = u.host ?: return false
        val hostOk = host == "*" || h == host || (host.startsWith("*.") && (h == host.drop(2) || h.endsWith(host.drop(1))))
        val full = (u.encodedPath ?: "/") + (u.encodedQuery?.let { "?$it" } ?: "")
        return (scheme == "*" || scheme == u.scheme) && hostOk && glob(path, full.ifEmpty { "/" })
    }

    private fun runExtensions(view: WebView, url: String) {
        if (!isWeb(url)) return
        extDir.listFiles()?.filter { it.extension == "js" }?.forEach { f ->
            val code = f.readText()
            if (meta(code, "match").any { matches(it, url) })
                view.evaluateJavascript("(function(){\n$code\n})();", null)
        }
    }

    private fun toUrl(text: String): String = when {
        isWeb(text) -> text
        !text.contains(' ') && text.substringBefore('/').endsWith(".onion") -> "http://$text"
        Patterns.WEB_URL.matcher(text).matches() -> "https://$text"
        else -> "https://www.google.com/search?q=" + Uri.encode(text)
    }
}
