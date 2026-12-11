package org.lvs.logs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The tablet's shared storage for Citadel's file manager (through Sentinel): list, create,
 * rename, move, delete, thumbnails; contents read (a file, or several and folders as a zip)
 * and written through pipes. Only inside /storage/emulated/0; paths are given relative to it
 * ("/Download/a.pdf") and checked after resolving links.
 */
object Files {
    private val ROOT = File("/storage/emulated/0")
    private val rootCanon: String by lazy { ROOT.canonicalPath }
    private val STORED = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "mp4", "mkv", "webm", "mov", "3gp", "mp3",
        "m4a", "aac", "ogg", "opus", "flac", "zip", "apk", "gz", "xz", "7z", "rar", "pdf", "lvsbak")
    private val IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
    private val VIDEOS = setOf("mp4", "mkv", "webm", "mov", "3gp")

    class Fail(msg: String) : Exception(msg)

    /** A path relative to the root, resolved and checked; with [mustExist] it must exist. */
    fun resolve(rel: String, mustExist: Boolean = true): File {
        if (rel.length > 4096 || rel.contains('\u0000')) throw Fail("bad path")
        val f = File(ROOT, rel.trimStart('/'))
        val canon = f.canonicalPath
        if (canon != rootCanon && !canon.startsWith("$rootCanon/")) throw Fail("outside the tablet's storage")
        if (mustExist && !f.exists()) throw Fail("not found")
        return File(canon)
    }

    private fun rel(f: File): String = f.canonicalPath.removePrefix(rootCanon).ifEmpty { "/" }

    private fun checkName(name: String): String {
        val n = name.trim()
        if (n.isEmpty() || n == "." || n == ".." || n.contains('/') || n.contains('\u0000') || n.toByteArray().size > 255) {
            throw Fail("bad name")
        }
        return n
    }

    private fun entry(f: File): JSONObject {
        val o = JSONObject().put("n", f.name).put("m", f.lastModified())
        if (f.isDirectory) {
            o.put("d", true).put("c", f.list()?.size ?: 0)
        } else {
            o.put("s", f.length())
        }
        if (f.name.startsWith(".")) o.put("h", true)
        return o
    }

    /** "name (2).ext" if [name] is taken in [dir]. */
    private fun free(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        var i = 2
        while (f.exists()) f = File(dir, "$base ($i)$ext").also { i++ }
        return f
    }

    private fun space(): JSONObject {
        val st = StatFs(ROOT.path)
        return JSONObject().put("free", st.availableBytes).put("total", st.totalBytes)
    }

    /** The JSON operations. */
    fun op(a: JSONObject): String {
        val out = when (a.optString("op")) {
            "ls" -> {
                val dir = resolve(a.optString("path", "/"))
                if (!dir.isDirectory) throw Fail("not a folder")
                val list = JSONArray()
                (dir.listFiles() ?: throw Fail("cannot read this folder")).forEach { list.put(entry(it)) }
                space().put("path", rel(dir)).put("entries", list)
            }
            "stat" -> {
                val list = JSONArray()
                paths(a).forEach { p -> resolve(p).let { list.put(entry(it).put("p", rel(it))) } }
                JSONObject().put("entries", list)
            }
            "mkdir" -> {
                val parent = resolve(a.optString("path", "/"))
                val name = checkName(a.optString("name"))
                val f = if (a.optBoolean("unique")) free(parent, name) else File(parent, name)
                if (f.exists()) throw Fail("exists")
                if (!f.mkdirs()) throw Fail("cannot create the folder")
                JSONObject().put("entry", entry(f))
            }
            "rename" -> {
                val f = resolve(a.optString("path"))
                if (rel(f) == "/") throw Fail("not the root")
                val to = File(f.parentFile, checkName(a.optString("name")))
                if (to.exists() && !to.name.equals(f.name, ignoreCase = true)) throw Fail("exists")
                if (!f.renameTo(to)) throw Fail("cannot rename")
                JSONObject().put("entry", entry(to))
            }
            "move" -> {
                val to = resolve(a.optString("to"))
                if (!to.isDirectory) throw Fail("not a folder")
                val moved = JSONArray()
                for (p in paths(a)) {
                    val f = resolve(p)
                    if (rel(f) == "/") throw Fail("not the root")
                    if (to.path == f.path || to.path.startsWith(f.path + "/")) throw Fail("a folder cannot go inside itself")
                    if (f.parentFile?.path == to.path) continue
                    val dest = File(to, f.name)
                    if (dest.exists()) throw Fail("exists: ${f.name}")
                    if (!f.renameTo(dest)) {
                        // another file system: copy, then delete
                        f.copyRecursively(dest, overwrite = false)
                        f.deleteRecursively()
                    }
                    moved.put(f.name)
                }
                JSONObject().put("moved", moved)
            }
            "delete" -> {
                var n = 0
                for (p in paths(a)) {
                    val f = resolve(p)
                    if (rel(f) == "/") throw Fail("not the root")
                    if (!f.deleteRecursively()) throw Fail("cannot delete ${f.name}")
                    n++
                }
                JSONObject().put("deleted", n).put("space", space())
            }
            "space" -> space()
            else -> throw IllegalArgumentException("op")
        }
        return out.toString()
    }

    private fun paths(a: JSONObject): List<String> {
        val arr = a.optJSONArray("paths") ?: throw Fail("no paths")
        if (arr.length() == 0 || arr.length() > 1000) throw Fail("no paths")
        return (0 until arr.length()).map { arr.getString(it) }
    }

    /** A small JPEG of an image or video (the longest side about [size] px), or null. */
    fun thumb(path: String, size: Int): ByteArray? {
        val f = resolve(path)
        val bmp: Bitmap = when (f.extension.lowercase()) {
            in IMAGES -> {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                var sample = 1
                while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= size) sample *= 2
                BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            }
            in VIDEOS -> try {
                ThumbnailUtils.createVideoThumbnail(f, Size(size, size), null)
            } catch (e: IOException) {
                return null
            }
            else -> return null
        }
        val scale = minOf(1f, size.toFloat() / maxOf(bmp.width, bmp.height))
        val small = if (scale < 1f) {
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        } else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 78, out)
        return out.toByteArray()
    }

    /** One file as it is, or (several, or a folder) a zip, into [pipe]. */
    fun read(paths: List<String>, zip: Boolean, pipe: ParcelFileDescriptor) {
        val files = paths.map { resolve(it) }
        ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { raw ->
            if (!zip && files.size == 1 && files[0].isFile) {
                FileInputStream(files[0]).use { it.copyTo(raw, 64 * 1024) }
                return
            }
            ZipOutputStream(BufferedOutputStream(raw, 64 * 1024)).use { z ->
                for (f in files) add(z, f, f.name)
            }
        }
    }

    private fun add(z: ZipOutputStream, f: File, name: String) {
        if (f.isDirectory) {
            z.putNextEntry(ZipEntry("$name/").apply { time = f.lastModified() })
            z.closeEntry()
            f.listFiles()?.sortedBy { it.name }?.forEach { add(z, it, "$name/${it.name}") }
            return
        }
        // already compressed formats as they are (fast on the tablet), the rest compressed a little
        z.setLevel(if (f.extension.lowercase() in STORED) Deflater.NO_COMPRESSION else 1)
        z.putNextEntry(ZipEntry(name).apply { time = f.lastModified() })
        try {
            FileInputStream(f).use { it.copyTo(z, 64 * 1024) }
        } catch (e: IOException) {
            // unreadable: left empty in the zip
        }
        z.closeEntry()
    }

    /**
     * Writes [size] bytes from [pipe] to [path] (folders made as needed). [mode]: "replace",
     * "keep" (another name if taken) or "fail". Through a temporary file: nothing is left
     * behind if the transfer stops.
     */
    fun write(path: String, size: Long, mode: String, pipe: ParcelFileDescriptor): String {
        val target0 = resolve(path, mustExist = false)
        checkName(target0.name)
        val dir = target0.parentFile ?: throw Fail("bad path")
        if (!dir.isDirectory && !dir.mkdirs()) throw Fail("cannot create the folder")
        if (size > StatFs(ROOT.path).availableBytes - 64L * 1024 * 1024) throw Fail("not enough space on the tablet")
        val target = when {
            !target0.exists() -> target0
            target0.isDirectory -> throw Fail("a folder has this name")
            mode == "replace" -> target0
            mode == "keep" -> free(dir, target0.name)
            else -> throw Fail("exists")
        }
        val tmp = File(dir, ".${target.name}.lvs-part")
        var n = 0L
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        n += r
                        if (n > size) throw Fail("more data than announced")
                        out.write(buf, 0, r)
                    }
                    out.fd.sync()
                }
            }
            if (n != size) throw Fail("transfer stopped")
            if (target.exists() && !target.delete()) throw Fail("cannot replace ${target.name}")
            if (!tmp.renameTo(target)) throw Fail("cannot write ${target.name}")
        } finally {
            tmp.delete()
        }
        return JSONObject().put("entry", entry(target)).put("path", rel(target)).toString()
    }
}
