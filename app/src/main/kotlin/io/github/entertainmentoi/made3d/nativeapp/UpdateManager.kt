package io.github.entertainmentoi.made3d.nativeapp

import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class FetchResult {
    data class Ok(val manifest: AppManifest) : FetchResult()
    /** El sitio respondió pero no publica app-files.json. */
    object Missing : FetchResult()
    /** Sin conexión, tiempo agotado o respuesta inválida. */
    object Offline : FetchResult()
}

data class DeployInfo(val sha: String, val updatedAtMs: Long)

class UpdateManager(private val store: WebStore) {

    private fun open(url: String, connectTimeoutMs: Int = 10_000, readTimeoutMs: Int = 25_000): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeoutMs
        c.useCaches = false
        c.instanceFollowRedirects = true
        c.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
        c.setRequestProperty("Pragma", "no-cache")
        c.setRequestProperty("User-Agent", "Made3DNative")
        return c
    }

    fun fetchRemoteManifest(): FetchResult {
        return try {
            val c = open(Config.BASE_URL + Config.MANIFEST_NAME + "?t=" + System.currentTimeMillis())
            try {
                when (c.responseCode) {
                    200 -> {
                        val raw = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        FetchResult.Ok(AppManifest.parse(raw))
                    }
                    404 -> FetchResult.Missing
                    else -> FetchResult.Offline
                }
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            Log.w(Config.TAG, "fetchRemoteManifest: ${e.javaClass.simpleName}: ${e.message}")
            FetchResult.Offline
        }
    }

    private fun parseIsoUtcMs(raw: String): Long {
        if (raw.length < 19) return 0L
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(raw.substring(0, 19))?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun fetchLatestDeployInfo(): DeployInfo? {
        return try {
            val c = open(Config.GITHUB_API_LATEST_DEPLOY, connectTimeoutMs = 8_000, readTimeoutMs = 10_000)
            c.setRequestProperty("Accept", "application/vnd.github+json")
            try {
                if (c.responseCode != 200) return null
                val raw = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: return null
                if (runs.length() == 0) return null
                val run = runs.getJSONObject(0)
                val sha = run.optString("head_sha", "").trim()
                val updatedAtMs = parseIsoUtcMs(run.optString("updated_at", "").trim())
                DeployInfo(sha, updatedAtMs)
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            Log.w(Config.TAG, "fetchLatestDeployInfo: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * GitHub Pages cachea app-files.json hasta 10 min e ignora ?t=...
     * Compara el último deploy exitoso con el commit/fecha del manifiesto descargado.
     */
    fun isCdnStaleBehindLatestDeploy(remote: AppManifest): Boolean {
        val deploy = fetchLatestDeployInfo() ?: return false
        if (remote.commit.isNotEmpty() && deploy.sha.isNotEmpty()) {
            return remote.commit != deploy.sha
        }
        val generatedAtMs = parseIsoUtcMs(remote.generatedAt)
        if (generatedAtMs > 0L && deploy.updatedAtMs > 0L) {
            return deploy.updatedAtMs > generatedAtMs + 120_000L
        }
        return false
    }

    private fun encodePath(p: String) = p.split('/').joinToString("/") { Uri.encode(it) }

    private fun downloadOne(entry: FileEntry, target: File, onBytes: (Long) -> Unit) {
        target.parentFile?.mkdirs()
        val c = open(Config.BASE_URL + encodePath(entry.path) + "?v=" + entry.sha256.take(12))
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode} en ${entry.path}")
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { ins ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        onBytes(n.toLong())
                    }
                }
            }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (got != entry.sha256) {
                throw IllegalStateException("SHA-256 distinto en ${entry.path} (esperado ${entry.sha256.take(8)}, obtenido ${got.take(8)})")
            }
        } finally {
            c.disconnect()
        }
    }

    /**
     * Descarga la versión [remote] a una carpeta temporal (reutilizando los archivos que no cambiaron)
     * y, solo si todo salió bien, la deja como versión actual. Si algo falla, la versión guardada no se toca.
     * Bloqueante: llamar desde un hilo de fondo.
     */
    fun download(remote: AppManifest, onProgress: (done: Long, total: Long) -> Unit): Boolean {
        val tmp = File(store.root, "tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val local = store.currentManifest()?.files?.associateBy { it.path } ?: emptyMap()

        val toDownload = ArrayList<FileEntry>()
        for (e in remote.files) {
            val old = local[e.path]
            val oldFile = if (old != null && old.sha256 == e.sha256) File(store.currentDir, e.path) else null
            if (oldFile != null && oldFile.isFile && oldFile.length() == e.size) {
                val dest = File(tmp, e.path)
                dest.parentFile?.mkdirs()
                oldFile.copyTo(dest, overwrite = true)
            } else {
                toDownload.add(e)
            }
        }

        val total = toDownload.sumOf { it.size }.coerceAtLeast(1L)
        val done = AtomicLong(0)
        val failed = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = toDownload.map { e ->
                pool.submit(Callable {
                    if (failed.get()) return@Callable
                    try {
                        downloadOne(e, File(tmp, e.path)) { n -> onProgress(done.addAndGet(n), total) }
                    } catch (ex: Exception) {
                        failed.set(true)
                        throw ex
                    }
                })
            }
            for (f in futures) f.get()
        } catch (ex: Exception) {
            Log.e(Config.TAG, "Descarga fallida: ${ex.message}")
            pool.shutdownNow()
            tmp.deleteRecursively()
            return false
        }
        pool.shutdown()

        for (e in remote.files) {
            val f = File(tmp, e.path)
            if (!f.isFile || f.length() != e.size) {
                Log.e(Config.TAG, "Falta o tamaño incorrecto: ${e.path}")
                tmp.deleteRecursively()
                return false
            }
        }
        val old = File(store.root, "old")
        old.deleteRecursively()
        val hadCurrent = store.currentDir.exists()
        if (hadCurrent && !store.currentDir.renameTo(old)) {
            tmp.deleteRecursively()
            return false
        }
        if (!tmp.renameTo(store.currentDir)) {
            if (hadCurrent) old.renameTo(store.currentDir)
            tmp.deleteRecursively()
            return false
        }
        val manifestTmp = File(store.root, "current.json.tmp")
        manifestTmp.writeText(remote.raw, Charsets.UTF_8)
        if (!manifestTmp.renameTo(store.manifestFile)) {
            store.manifestFile.delete()
            manifestTmp.renameTo(store.manifestFile)
        }
        old.deleteRecursively()
        return true
    }
}