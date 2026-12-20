package io.github.entertainmentoi.made3d.nativeapp

import android.content.Context
import org.json.JSONObject
import java.io.File

data class FileEntry(val path: String, val sha256: String, val size: Long)

data class AppManifest(
    val id: String,
    val files: List<FileEntry>,
    val raw: String,
    val commit: String = "",
    val generatedAt: String = ""
) {
    companion object {
        fun parse(raw: String): AppManifest {
            val obj = JSONObject(raw)
            val arr = obj.getJSONArray("files")
            val list = ArrayList<FileEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val path = f.getString("path")
                require(isSafePath(path)) { "Ruta no válida en el manifiesto: $path" }
                list.add(FileEntry(path, f.getString("sha256").lowercase(), f.getLong("size")))
            }
            require(list.any { it.path == "index.html" }) { "El manifiesto no incluye index.html" }
            return AppManifest(
                id = obj.getString("id"),
                files = list,
                raw = raw,
                commit = obj.optString("commit", "").trim(),
                generatedAt = obj.optString("generatedAt", "").trim()
            )
        }

        fun isSafePath(p: String): Boolean =
            p.isNotEmpty() && !p.startsWith("/") && !p.contains("\\") &&
                p.split('/').none { it == ".." || it.isEmpty() }
    }
}

/** Copia local de la web (el contenido de dist/ publicado en GitHub Pages). */
class WebStore(context: Context) {
    val root = File(context.filesDir, "web")
    val currentDir = File(root, "current")
    val manifestFile = File(root, "current.json")

    fun hasSnapshot(): Boolean = manifestFile.isFile && File(currentDir, "index.html").isFile

    fun currentManifest(): AppManifest? = try {
        if (manifestFile.isFile) AppManifest.parse(manifestFile.readText(Charsets.UTF_8)) else null
    } catch (_: Exception) {
        null
    }

    fun currentId(): String? = currentManifest()?.id

    /** Devuelve el archivo local de una ruta relativa a BASE_PATH, o null si no existe o es insegura. */
    fun resolve(rel: String): File? {
        if (rel.contains("..")) return null
        return try {
            val base = currentDir.canonicalFile
            val f = File(base, rel).canonicalFile
            if (f.path.startsWith(base.path + File.separator) && f.isFile) f else null
        } catch (_: Exception) {
            null
        }
    }
}