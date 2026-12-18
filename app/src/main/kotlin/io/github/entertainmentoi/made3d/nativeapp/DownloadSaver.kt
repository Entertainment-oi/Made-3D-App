package io.github.entertainmentoi.made3d.nativeapp

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/** Guarda archivos en la carpeta Descargas (MediaStore en Android 10+, archivo directo en Android 7-9). */
class DownloadSaver(private val context: Context) {

    class Session(val out: OutputStream, val uri: Uri?, val file: File?, val name: String)

    private fun safeName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.')
        return if (cleaned.isEmpty()) "made3d-${System.currentTimeMillis()}" else cleaned.take(120)
    }

    private fun mimeFor(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "glb" -> "model/gltf-binary"
            "gltf" -> "model/gltf+json"
            "zip" -> "application/zip"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    fun open(rawName: String): Session? {
        val name = safeName(rawName)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mimeFor(name))
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val out = context.contentResolver.openOutputStream(uri) ?: return null
                Session(out, uri, null, name)
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var f = File(dir, name)
                var i = 1
                val base = name.substringBeforeLast('.', name)
                val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
                while (f.exists()) {
                    f = File(dir, "$base ($i)$ext")
                    i++
                }
                Session(FileOutputStream(f), null, f, f.name)
            }
        } catch (e: Exception) {
            android.util.Log.e(Config.TAG, "DownloadSaver.open: ${e.message}")
            null
        }
    }

    fun finish(s: Session, ok: Boolean) {
        try { s.out.flush() } catch (_: Exception) {}
        try { s.out.close() } catch (_: Exception) {}
        if (s.uri != null) {
            if (ok) {
                val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                context.contentResolver.update(s.uri, values, null, null)
            } else {
                context.contentResolver.delete(s.uri, null, null)
            }
        } else if (s.file != null) {
            if (ok) {
                MediaScannerConnection.scanFile(context, arrayOf(s.file.absolutePath), null, null)
            } else {
                s.file.delete()
            }
        }
    }
}