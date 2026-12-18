package io.github.entertainmentoi.made3d.nativeapp

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.OutputStream

/**
 * Carpeta del dispositivo elegida por el usuario (Storage Access Framework).
 * La web la ve como un FileSystemDirectoryHandle gracias a made3d_native_bridge.js.
 * Todos los métodos devuelven texto JSON o valores simples; nunca lanzan excepciones.
 */
class FolderStore(private val context: Context) {

    private companion object {
        const val WRITE_BUFFER_SIZE = 256 * 1024
    }

    private val cr get() = context.contentResolver
    private val writes = HashMap<Int, OutputStream>()
    private var nextWriteId = 1

    private class Child(val id: String, val name: String, val isDir: Boolean)

    private fun docUri(tree: String, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree), docId)

    private fun queryString(uri: Uri, col: String): String? = try {
        cr.query(uri, arrayOf(col), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun children(tree: String, parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(tree), parentId)
        val out = ArrayList<Child>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        cr.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out.add(Child(c.getString(0), c.getString(1) ?: "", c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR))
            }
        }
        return out
    }

    private fun fail(err: String, msg: String = ""): String =
        JSONObject().put("ok", false).put("err", err).put("msg", msg).toString()

    /** ¿Sigue vigente el permiso de lectura y escritura de esa carpeta? */
    fun hasPermission(tree: String): Boolean = try {
        val t = Uri.parse(tree)
        cr.persistedUriPermissions.any { it.uri == t && it.isReadPermission && it.isWritePermission }
    } catch (_: Exception) {
        false
    }

    fun describeRoot(treeUri: Uri): JSONObject {
        val id = DocumentsContract.getTreeDocumentId(treeUri)
        val name = queryString(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        ) ?: "Carpeta local"
        return JSONObject().put("tree", treeUri.toString()).put("id", id).put("name", name)
    }

    /** [{id, name, dir}] o null si falla. */
    fun list(tree: String, id: String): String? = try {
        val arr = JSONArray()
        for (c in children(tree, id)) {
            arr.put(JSONObject().put("id", c.id).put("name", c.name).put("dir", c.isDir))
        }
        arr.toString()
    } catch (e: Exception) {
        Log.w(Config.TAG, "fs list: ${e.message}")
        null
    }

    /** Busca (y si [create] crea) un archivo o subcarpeta. */
    fun getOrCreate(tree: String, parentId: String, name: String, dir: Boolean, create: Boolean): String {
        return try {
            val found = children(tree, parentId).firstOrNull { it.name == name }
            if (found != null) {
                if (found.isDir != dir) return fail("TypeMismatchError")
                return JSONObject().put("ok", true).put("id", found.id).put("name", found.name).toString()
            }
            if (!create) return fail("NotFoundError")
            val mime = if (dir) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
            var created = DocumentsContract.createDocument(cr, docUri(tree, parentId), mime, name)
                ?: return fail("NotAllowedError")
            val realName = queryString(created, DocumentsContract.Document.COLUMN_DISPLAY_NAME) ?: name
            if (realName != name) {
                try {
                    DocumentsContract.renameDocument(cr, created, name)?.let { created = it }
                } catch (_: Exception) {
                }
            }
            JSONObject().put("ok", true).put("id", DocumentsContract.getDocumentId(created)).put("name", name).toString()
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs getOrCreate: ${e.message}")
            fail("NotAllowedError")
        }
    }

    fun remove(tree: String, parentId: String, name: String): String {
        return try {
            val found = children(tree, parentId).firstOrNull { it.name == name } ?: return fail("NotFoundError")
            if (DocumentsContract.deleteDocument(cr, docUri(tree, found.id))) {
                JSONObject().put("ok", true).toString()
            } else {
                fail("NotAllowedError", "el proveedor de archivos no permitió borrarlo")
            }
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs remove: ${e.message}")
            fail("NotAllowedError", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    /** {size, modified} o null. */
    fun stat(tree: String, id: String): String? = try {
        val cols = arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        cr.query(docUri(tree, id), cols, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val size = if (c.isNull(0)) 0L else c.getLong(0)
                val mod = if (c.isNull(1)) 0L else c.getLong(1)
                JSONObject().put("size", size).put("modified", mod).toString()
            } else null
        }
    } catch (e: Exception) {
        Log.w(Config.TAG, "fs stat: ${e.message}")
        null
    }

    /** Un trozo del archivo en base64 (null si falla). */
    fun read(tree: String, id: String, offset: Long, len: Int): String? {
        if (len <= 0) return ""
        return try {
            val uri = docUri(tree, id)
            val buf = ByteArray(len)
            var total = 0
            var viaFd = false
            try {
                cr.openFileDescriptor(uri, "r")?.use { pfd ->
                    Os.lseek(pfd.fileDescriptor, offset, OsConstants.SEEK_SET)
                    while (total < len) {
                        val n = Os.read(pfd.fileDescriptor, buf, total, len - total)
                        if (n <= 0) break
                        total += n
                    }
                    viaFd = true
                }
            } catch (_: Exception) {
                total = 0
            }
            if (!viaFd) {
                cr.openInputStream(uri)?.use { ins ->
                    var skipped = 0L
                    while (skipped < offset) {
                        val s = ins.skip(offset - skipped)
                        if (s <= 0) break
                        skipped += s
                    }
                    while (total < len) {
                        val n = ins.read(buf, total, len - total)
                        if (n <= 0) break
                        total += n
                    }
                }
            }
            Base64.encodeToString(buf, 0, total, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs read: ${e.message}")
            null
        }
    }

    /** Abre el archivo para escribir desde cero. Devuelve un id de sesión, o -1. */
    fun openWrite(tree: String, id: String): Int {
        return try {
            val rawOut = cr.openOutputStream(docUri(tree, id), "wt") ?: return -1
            val buffered = BufferedOutputStream(rawOut, WRITE_BUFFER_SIZE)
            synchronized(writes) {
                val sid = nextWriteId++
                writes[sid] = buffered
                sid
            }
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs openWrite: ${e.message}")
            -1
        }
    }

    fun write(sid: Int, base64: String): Boolean {
        val out = synchronized(writes) { writes[sid] } ?: return false
        return try {
            out.write(Base64.decode(base64, Base64.DEFAULT))
            true
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs write: ${e.message}")
            false
        }
    }

    fun closeWrite(sid: Int): Boolean {
        val out = synchronized(writes) { writes.remove(sid) } ?: return false
        return try {
            out.flush()
            true
        } catch (e: Exception) {
            Log.w(Config.TAG, "fs closeWrite: ${e.message}")
            false
        } finally {
            try {
                out.close()
            } catch (_: Exception) {
            }
        }
    }

    fun abortWrite(sid: Int) {
        val out = synchronized(writes) { writes.remove(sid) } ?: return
        try {
            out.close()
        } catch (_: Exception) {
        }
    }
}