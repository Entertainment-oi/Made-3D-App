package io.github.entertainmentoi.made3d.nativeapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.util.concurrent.Executors

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var store: WebStore
    private lateinit var updater: UpdateManager
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private var bridgeJs: ByteArray = ByteArray(0)

    private var overlay: FrameLayout? = null
    private var overlayText: TextView? = null
    private var overlayBar: ProgressBar? = null

    private val io = Executors.newSingleThreadExecutor()
    val folders: FolderStore by lazy { FolderStore(applicationContext) }
    private var pendingTreeToken = -1
    private var folderResultReady = false
    private var folderResultToken = -1
    private var folderResultJson: String? = null
    private var busy = false
    private var lastCheckAt = 0L
    private var declinedId: String? = null
    @Volatile private var lastProgressPost = 0L

    private var orientationMode = "landscape"
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    private val headRegex = Regex("<head(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val htmlRegex = Regex("<html(\\s[^>]*)?>", RegexOption.IGNORE_CASE)

    // ───────────────────────── Ciclo de vida ─────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(Config.PREFS, MODE_PRIVATE)
        // Se aplica antes de crear ninguna vista: la ventana ya nace con la orientación elegida.
        setOrientationMode(prefs.getString(Config.PREF_ORIENTATION, "landscape") ?: "landscape", persist = false)
        window.setBackgroundDrawable(ColorDrawable(Config.BG_COLOR))
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        store = WebStore(this)
        updater = UpdateManager(store)
        bridgeJs = assets.open("made3d_native_bridge.js").use { it.readBytes() }

        root = FrameLayout(this)
        root.setBackgroundColor(Config.BG_COLOR)
        webView = createWebView()
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        applyImmersive()
        requestLegacyStoragePermission()
        requestNotificationPermission()

        if (store.hasSnapshot()) loadApp() else firstRun()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        deliverFolderResult()
        if (store.hasSnapshot() && !busy) checkForUpdate()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdown()
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersive()
    }

    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        if (busy) return
        if (webView.canGoBack()) webView.goBack() else finish()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            StreakNotificationReceiver.rescheduleAllFromPrefs(applicationContext)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_TREE) {
            val token = pendingTreeToken
            pendingTreeToken = -1
            var json: String? = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    json = folders.describeRoot(uri).toString()
                } catch (e: Exception) {
                    Log.e(Config.TAG, "Carpeta: ${e.message}")
                    toast("No se pudo usar esa carpeta. Prueba con otra dentro de Documentos.")
                }
            }
            folderResultToken = token
            folderResultJson = json
            folderResultReady = true
        }
        if (requestCode == REQ_FILE) {
            val cb = fileCallback
            fileCallback = null
            val result = if (resultCode == RESULT_OK) {
                WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            } else null
            cb?.onReceiveValue(result)
        }
    }

    // ───────────────────────── Orientación y pantalla ─────────────────────────

    fun setOrientationMode(mode: String, persist: Boolean) {
        orientationMode = mode
        requestedOrientation = when (mode) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (persist) prefs.edit().putString(Config.PREF_ORIENTATION, mode).apply()
    }

    fun currentOrientationMode(): String = orientationMode

    fun currentWebVersion(): String = store.currentId() ?: ""

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun applyImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun requestLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT in 23..28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    // ───────────────────────── Carpeta del dispositivo ─────────────────────────

    fun pickFolder(token: Int) {
        pendingTreeToken = token
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(intent, REQ_TREE)
        } catch (e: Exception) {
            pendingTreeToken = -1
            toast("Este teléfono no tiene selector de carpetas.")
            sendFolderResult(token, null)
        }
    }

    private fun sendFolderResult(token: Int, json: String?) {
        if (token < 0 || !::webView.isInitialized) return
        val arg = if (json == null) "null" else JSONObject.quote(json)
        webView.evaluateJavascript("window.__made3dFolderResult&&window.__made3dFolderResult($token,$arg)", null)
    }

    /** El resultado se entrega al volver a primer plano, cuando el WebView ya está activo otra vez. */
    private fun deliverFolderResult() {
        if (!folderResultReady || !::webView.isInitialized) return
        val token = folderResultToken
        val json = folderResultJson
        folderResultReady = false
        folderResultToken = -1
        folderResultJson = null
        webView.post { sendFolderResult(token, json) }
    }

    // ───────────────────────── WebView ─────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(this)
        wv.setBackgroundColor(Config.BG_COLOR)
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false

        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.textZoom = 100
        s.setSupportMultipleWindows(false)
        s.setGeolocationEnabled(false)
        s.userAgentString = s.userAgentString + " Made3DNative/1"

        wv.addJavascriptInterface(NativeBridge(this), "Made3DNative")
        wv.webViewClient = client
        wv.webChromeClient = chrome
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownload(url, userAgent, contentDisposition, mimeType)
        }
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        return wv
    }

    private fun loadApp() {
        webView.loadUrl(Config.BASE_URL)
    }

    private val client = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            return if (request == null) null else serveLocal(request)
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            if (request == null || !request.isForMainFrame) return false
            val u = request.url
            val scheme = u.scheme ?: ""
            if (scheme == "blob" || scheme == "data" || scheme == "about" || scheme == "javascript") return false
            if (scheme == "https" && u.host == Config.HOST && (u.path ?: "").startsWith(Config.BASE_PATH)) return false
            try {
                startActivity(Intent(Intent.ACTION_VIEW, u))
            } catch (_: Exception) {
            }
            return true
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.e(Config.TAG, "El proceso del WebView se cerró; se recrea la vista")
            root.removeView(webView)
            webView.destroy()
            webView = createWebView()
            root.addView(webView, 0, FrameLayout.LayoutParams(-1, -1))
            loadApp()
            return true
        }
    }

    private val chrome = object : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            if (filePathCallback == null) return false
            fileCallback?.onReceiveValue(null)
            fileCallback = filePathCallback
            // Selector propio: el que arma el WebView filtra por extensión y esconde .made3d, .fbx, etc.
            val accept = fileChooserParams?.acceptTypes?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
            val mimeOnly = accept.isNotEmpty() && accept.all { it.contains('/') && !it.startsWith('.') }
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                if (mimeOnly) putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
            return try {
                startActivityForResult(intent, REQ_FILE)
                true
            } catch (e: Exception) {
                fileCallback = null
                filePathCallback.onReceiveValue(null)
                false
            }
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) return
            if (customView != null) {
                callback?.onCustomViewHidden()
                return
            }
            customView = view
            customCallback = callback
            view.setBackgroundColor(Config.BG_COLOR)
            root.addView(view, FrameLayout.LayoutParams(-1, -1))
            webView.visibility = View.INVISIBLE
            applyImmersive()
        }

        override fun onHideCustomView() {
            hideCustomView()
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }

        override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
            if (m != null && (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR ||
                    m.messageLevel() == ConsoleMessage.MessageLevel.WARNING)
            ) {
                Log.w(Config.TAG, "console ${m.messageLevel()}: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
            }
            return true
        }
    }

    private fun hideCustomView() {
        val v = customView ?: return
        root.removeView(v)
        customView = null
        webView.visibility = View.VISIBLE
        customCallback?.onCustomViewHidden()
        customCallback = null
    }

    // ───────────────────────── Web guardada en el teléfono ─────────────────────────

    private fun serveLocal(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        if (request.method != "GET" || uri.scheme != "https" || uri.host != Config.HOST) return null
        val path = uri.path ?: return null
        if (!path.startsWith(Config.BASE_PATH)) return null
        var rel = path.substring(Config.BASE_PATH.length)
        if (rel.isEmpty() || rel.endsWith("/")) rel += "index.html"
        if (rel == Config.BRIDGE_SCRIPT_NAME) {
            return WebResourceResponse("text/javascript", "utf-8", ByteArrayInputStream(bridgeJs))
        }
        val file = store.resolve(rel) ?: return null // no está guardado: que lo pida a internet
        return try {
            val mime = mimeFor(file.name)
            val headers = mapOf("Cache-Control" to "no-cache", "Access-Control-Allow-Origin" to "*")
            if (mime == "text/html") {
                val html = injectBridge(file.readText(Charsets.UTF_8))
                WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
            } else {
                val enc = if (isTextMime(mime)) "utf-8" else null
                WebResourceResponse(mime, enc, 200, "OK", headers, FileInputStream(file))
            }
        } catch (e: Exception) {
            Log.w(Config.TAG, "serveLocal $rel: ${e.message}")
            null
        }
    }

    private fun injectBridge(html: String): String {
        val tag = "<script src=\"${Config.BASE_PATH}${Config.BRIDGE_SCRIPT_NAME}\"></script>"
        val head = headRegex.find(html)
        if (head != null) {
            val at = head.range.last + 1
            return html.substring(0, at) + tag + html.substring(at)
        }
        val htmlTag = htmlRegex.find(html)
        if (htmlTag != null) {
            val at = htmlTag.range.last + 1
            return html.substring(0, at) + tag + html.substring(at)
        }
        return tag + html
    }

    private fun isTextMime(m: String) =
        m.startsWith("text/") || m == "application/json" || m == "image/svg+xml" || m == "application/manifest+json"

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json", "map" -> "application/json"
        "webmanifest" -> "application/manifest+json"
        "wasm" -> "application/wasm"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "gif" -> "image/gif"
        "ico" -> "image/x-icon"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "glb" -> "model/gltf-binary"
        "gltf" -> "model/gltf+json"
        "txt" -> "text/plain"
        "xml" -> "text/xml"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        else -> "application/octet-stream"
    }

    // ───────────────────────── Primera vez y actualizaciones ─────────────────────────

    private fun firstRun() {
        busy = true
        showOverlay("Preparando Made3D\n(solo la primera vez; necesita internet)")
        io.execute {
            when (val r = updater.fetchRemoteManifest()) {
                is FetchResult.Ok -> {
                    val ok = runDownload(r.manifest)
                    runOnUiThread {
                        busy = false
                        hideOverlay()
                        if (ok) loadApp() else showFirstRunError("La descarga falló. Revisa tu conexión e inténtalo de nuevo.")
                    }
                }
                FetchResult.Missing -> runOnUiThread {
                    busy = false
                    hideOverlay()
                    showFirstRunError(
                        "El sitio aún no publica app-files.json. Sube los cambios al repositorio y espera a que GitHub Pages termine de desplegar."
                    )
                }
                FetchResult.Offline -> runOnUiThread {
                    busy = false
                    hideOverlay()
                    showFirstRunError("Sin conexión. La primera vez Made3D necesita internet para guardarse en el teléfono.")
                }
            }
        }
    }

    private fun showFirstRunError(msg: String) {
        if (isFinishing) return
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Made3D")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Reintentar") { _, _ -> firstRun() }
            .setNegativeButton("Salir") { _, _ -> finish() }
            .show()
    }

    private fun checkForUpdate() {
        if (busy) return
        val now = SystemClock.elapsedRealtime()
        if (lastCheckAt != 0L && now - lastCheckAt < 3 * 60 * 1000L) return
        lastCheckAt = now
        io.execute {
            val r = updater.fetchRemoteManifest()
            if (r is FetchResult.Ok) {
                val id = r.manifest.id
                if (id != store.currentId() && id != declinedId) {
                    runOnUiThread { if (!isFinishing && !busy) askUpdate(r.manifest) }
                }
            }
        }
    }

    private fun askUpdate(remote: AppManifest, manual: Boolean = false) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Actualización disponible")
            .setMessage("Hay una versión nueva de Made3D. ¿Actualizar ahora?\n\nGuarda tu proyecto antes: la app se recargará.")
            .setPositiveButton("Actualizar") { _, _ -> startUpdate(remote) }
            .setNegativeButton("Cancelar") { _, _ ->
                declinedId = remote.id
                if (manual) notifyWeb("available")
            }
            .setOnCancelListener {
                declinedId = remote.id
                if (manual) notifyWeb("available")
            }
            .setOnDismissListener { applyImmersive() }
            .show()
    }

    /** Lo llama el botón "Buscar actualizaciones" de la web (Ajustes → Información). Ignora el aviso espaciado y el "Cancelar" previo. */
    fun manualCheckForUpdate() {
        if (busy) {
            notifyWeb("busy")
            return
        }
        notifyWeb("checking")
        io.execute {
            val r = updater.fetchRemoteManifest()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                when (r) {
                    is FetchResult.Ok -> {
                        if (r.manifest.id != store.currentId()) {
                            declinedId = null
                            notifyWeb("available")
                            askUpdate(r.manifest, manual = true)
                        } else {
                            notifyWeb("uptodate")
                            toast("Ya tienes la última versión")
                        }
                    }
                    FetchResult.Missing -> {
                        notifyWeb("uptodate")
                        toast("Ya tienes la última versión")
                    }
                    FetchResult.Offline -> {
                        notifyWeb("offline")
                        toast("Sin conexión. No se pudo comprobar")
                    }
                }
            }
        }
    }

    /** Informa a la web del estado de la comprobación (solo existe en Ajustes). */
    private fun notifyWeb(state: String) {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "window.__made3dUpdateState&&window.__made3dUpdateState(" + JSONObject.quote(state) + ")", null
        )
    }

    private fun startUpdate(remote: AppManifest) {
        busy = true
        notifyWeb("updating")
        showOverlay("Descargando actualización…")
        io.execute {
            val ok = runDownload(remote)
            runOnUiThread {
                busy = false
                hideOverlay()
                if (ok) {
                    webView.clearCache(true)
                    loadApp()
                } else {
                    toast("No se pudo actualizar. Se sigue usando la versión guardada.")
                }
            }
        }
    }

    /** Bloqueante: se llama desde el hilo de fondo. */
    private fun runDownload(manifest: AppManifest): Boolean {
        return try {
            updater.download(manifest) { done, total ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressPost > 120 || done >= total) {
                    lastProgressPost = now
                    runOnUiThread { setProgress(done, total) }
                }
            }
        } catch (e: Exception) {
            Log.e(Config.TAG, "runDownload: ${e.message}")
            false
        }
    }

    // ───────────────────────── Pantalla de progreso ─────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showOverlay(text: String) {
        if (overlay == null) {
            val tv = TextView(this)
            tv.setTextColor(Color.WHITE)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            tv.gravity = Gravity.CENTER
            tv.setPadding(dp(24), 0, dp(24), dp(16))
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            bar.max = 1000
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.gravity = Gravity.CENTER_HORIZONTAL
            box.addView(tv, LinearLayout.LayoutParams(-2, -2))
            box.addView(bar, LinearLayout.LayoutParams(dp(280), -2))
            val frame = FrameLayout(this)
            frame.setBackgroundColor(Config.BG_COLOR)
            frame.isClickable = true
            frame.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            root.addView(frame, FrameLayout.LayoutParams(-1, -1))
            overlay = frame
            overlayText = tv
            overlayBar = bar
        }
        overlayText?.text = text
        overlayBar?.isIndeterminate = true
        overlay?.visibility = View.VISIBLE
        overlay?.bringToFront()
    }

    private fun setProgress(done: Long, total: Long) {
        val bar = overlayBar ?: return
        bar.isIndeterminate = false
        bar.progress = (done * 1000L / total.coerceAtLeast(1L)).toInt()
        val base = overlayText?.text?.toString()?.substringBefore("\n\n") ?: ""
        overlayText?.text = base + "\n\n" + "%.1f / %.1f MB".format(done / 1048576.0, total / 1048576.0)
    }

    private fun hideOverlay() {
        overlay?.visibility = View.GONE
    }

    // ───────────────────────── Descargas ─────────────────────────

    private fun handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            // Casos que el WebView no sabe descargar: el script inyectado lee el contenido y lo guarda vía Made3DNative.
            val js = "window.__made3dSaveFromUrl&&window.__made3dSaveFromUrl(" +
                JSONObject.quote(url) + "," + JSONObject.quote(name) + ")"
            webView.evaluateJavascript(js, null)
            return
        }
        if (url.startsWith("http")) {
            try {
                val req = DownloadManager.Request(Uri.parse(url))
                if (!mimeType.isNullOrEmpty()) req.setMimeType(mimeType)
                if (!userAgent.isNullOrEmpty()) req.addRequestHeader("User-Agent", userAgent)
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                toast("Descargando $name")
            } catch (e: Exception) {
                toast("No se pudo descargar: ${e.message}")
            }
        }
    }

    companion object {
        private const val REQ_FILE = 1001
        private const val REQ_STORAGE = 1002
        private const val REQ_TREE = 1003
        private const val REQ_NOTIF = 1004
    }
}