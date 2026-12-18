package io.github.entertainmentoi.made3d.nativeapp

import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class FetchResult {
    data class Ok(val manifest: AppManifest) : FetchResult()
    /** El sitio respondió pero no publica app-files.json (aún no se desplegó el cambio). */
    object Missing : FetchResult()
    /** Sin conexión, tiempo agotado o respuesta inválida. */
    object Offline : FetchResult()
}

class UpdateManager(private val store: WebStore) {

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 25_000
        c.useCaches = false
        c.setRequestProperty("Cache-Control", "no-cache")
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
            if (got != entry.sha256) throw IllegalStateException("SHA-256 distinto en ${entry.path}")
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

        // 1) Reutilizar lo que no cambió; 2) lo demás se descarga.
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

        // Verificación final y cambio de versión.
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
        manifestTmp.writeText(remote.raw)
        if (!manifestTmp.renameTo(store.manifestFile)) {
            store.manifestFile.delete()
            manifestTmp.renameTo(store.manifestFile)
        }
        old.deleteRecursively()
        return true
    }
}