package io.github.entertainmentoi.made3d.nativeapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.lang.ref.WeakReference

/** Objeto expuesto a la web como window.Made3DNative. Sus métodos se ejecutan en un hilo de WebView, no en el principal. */
class NativeBridge(activity: MainActivity) {
    private val ref = WeakReference(activity)
    private val saver = DownloadSaver(activity.applicationContext)
    private val folders = activity.folders
    private val sessions = HashMap<Int, DownloadSaver.Session>()
    private var nextId = 1

    @JavascriptInterface
    fun setOrientation(mode: String) {
        val m = if (mode == "portrait" || mode == "auto") mode else "landscape"
        val a = ref.get() ?: return
        a.runOnUiThread { a.setOrientationMode(m, persist = true) }
    }

    @JavascriptInterface
    fun getOrientation(): String = ref.get()?.currentOrientationMode() ?: "landscape"

    /** Botón "Buscar actualizaciones" de Ajustes → Información. La respuesta llega a window.__made3dUpdateState. */
    @JavascriptInterface
    fun checkForUpdates() {
        val a = ref.get() ?: return
        a.runOnUiThread { a.manualCheckForUpdate() }
    }

    @JavascriptInterface
    fun getWebVersion(): String = ref.get()?.currentWebVersion() ?: ""

    // ───────────── Recordatorios de Racha y Huevos (100 % local, sin servidor) ─────────────

    private fun ensureNotifPermission(a: MainActivity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            a.applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            a.runOnUiThread { a.requestNotificationPermission() }
        }
    }

    @JavascriptInterface
    fun scheduleStreakNotification(delayMs: Double, title: String, body: String) {
        val a = ref.get() ?: return
        ensureNotifPermission(a)
        StreakNotificationReceiver.scheduleStreak(a.applicationContext, delayMs.toLong(), title, body)
    }

    @JavascriptInterface
    fun cancelStreakNotification() {
        val a = ref.get() ?: return
        StreakNotificationReceiver.cancelStreak(a.applicationContext)
    }

    @JavascriptInterface
    fun scheduleEggNotification(uid: String, delayMs: Double, title: String, body: String) {
        val a = ref.get() ?: return
        ensureNotifPermission(a)
        StreakNotificationReceiver.scheduleEgg(a.applicationContext, uid, delayMs.toLong(), title, body)
    }

    @JavascriptInterface
    fun cancelAllEggNotifications() {
        val a = ref.get() ?: return
        StreakNotificationReceiver.cancelAllEggs(a.applicationContext)
    }

    @JavascriptInterface
    fun showStreakNotification(title: String, body: String, tag: String) {
        val a = ref.get() ?: return
        ensureNotifPermission(a)
        val safeTag = tag.ifBlank { "made3d-streak" }
        val notifId = if (safeTag == "made3d-streak-warning" || safeTag == "made3d-streak-reminder") {
            StreakNotificationReceiver.NOTIFICATION_ID
        } else {
            3000 + (safeTag.hashCode() and 0x0FFF)
        }
        StreakNotificationReceiver.showNow(a.applicationContext, title, body, safeTag, notifId)
    }

    // ───────────── Carpeta del dispositivo (la web la ve como showDirectoryPicker) ─────────────

    /** Abre el selector de carpetas de Android. El resultado llega a window.__made3dFolderResult(token, json|null). */
    @JavascriptInterface
    fun pickFolder(token: Int) {
        val a = ref.get() ?: return
        a.runOnUiThread { a.pickFolder(token) }
    }

    @JavascriptInterface
    fun fsHasPermission(tree: String): Boolean = folders.hasPermission(tree)

    @JavascriptInterface
    fun fsList(tree: String, id: String): String? = folders.list(tree, id)

    @JavascriptInterface
    fun fsGetOrCreate(tree: String, parentId: String, name: String, dir: Boolean, create: Boolean): String =
        folders.getOrCreate(tree, parentId, name, dir, create)

    @JavascriptInterface
    fun fsRemove(tree: String, parentId: String, name: String): String = folders.remove(tree, parentId, name)

    @JavascriptInterface
    fun fsStat(tree: String, id: String): String? = folders.stat(tree, id)

    @JavascriptInterface
    fun fsRead(tree: String, id: String, offset: Double, len: Int): String? = folders.read(tree, id, offset.toLong(), len)

    @JavascriptInterface
    fun fsOpenWrite(tree: String, id: String): Int = folders.openWrite(tree, id)

    @JavascriptInterface
    fun fsWrite(sid: Int, base64: String): Boolean = folders.write(sid, base64)

    @JavascriptInterface
    fun fsCloseWrite(sid: Int): Boolean = folders.closeWrite(sid)

    @JavascriptInterface
    fun fsAbortWrite(sid: Int) = folders.abortWrite(sid)

    @JavascriptInterface
    fun log(msg: String) {
        Log.i(Config.TAG, msg.take(2000))
    }

    @JavascriptInterface
    fun getInfo(): String {
        val o = JSONObject()
        o.put("sdk", Build.VERSION.SDK_INT)
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL)
        o.put("webView", if (Build.VERSION.SDK_INT >= 26) (WebView.getCurrentWebViewPackage()?.versionName ?: "?") else "?")
        o.put("webVersion", ref.get()?.currentWebVersion() ?: "")
        return o.toString()
    }

    @JavascriptInterface
    fun beginSave(name: String, mime: String): Int {
        val s = saver.open(name) ?: return -1
        synchronized(sessions) {
            val id = nextId++
            sessions[id] = s
            return id
        }
    }

    @JavascriptInterface
    fun appendSave(id: Int, base64: String): Boolean {
        val s = synchronized(sessions) { sessions[id] } ?: return false
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            synchronized(s) {
                s.out.write(bytes)
            }
            true
        } catch (e: Exception) {
            Log.e(Config.TAG, "appendSave: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    fun endSave(id: Int, ok: Boolean) {
        val s = synchronized(sessions) { sessions.remove(id) } ?: return
        try {
            synchronized(s) {
                saver.finish(s, ok)
            }
        } catch (e: Exception) {
            Log.e(Config.TAG, "endSave: ${e.message}")
        }
        val a = ref.get() ?: return
        a.runOnUiThread {
            a.toast(if (ok) "Guardado en Descargas: ${s.name}" else "No se pudo guardar ${s.name}")
        }
    }
}