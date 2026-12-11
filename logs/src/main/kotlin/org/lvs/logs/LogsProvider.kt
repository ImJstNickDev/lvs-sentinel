package org.lvs.logs

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Calls only for LVS Sentinel. "logcat": the last lines of the full system log (all apps), from
 * a level up, optionally filtered by a regular expression; no shell in between. "wifi_*":
 * the Wi-Fi networks ([WifiNetworks]): "output", or "error" with the reason. "stack_*": the
 * measurements and reports of a stackshot ([StackProbe]). "screen_*": the remote screen
 * ([ScreenStream]). "files_*": the file manager ([Files]).
 */
class LogsProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (!isSentinel(uid)) {
            Log.w(TAG, "refused call from uid $uid")
            throw SecurityException("only LVS Sentinel")
        }
        if (method.startsWith("wifi_")) {
            val ctx = context!!
            val token = Binder.clearCallingIdentity()
            try {
                val out = when (method) {
                    "wifi_scan" -> WifiNetworks.scan(ctx)
                    "wifi_update" -> WifiNetworks.update(ctx, org.json.JSONObject(arg ?: "{}"))
                    "wifi_forget" -> WifiNetworks.forget(ctx, arg ?: throw IllegalArgumentException("ssid"))
                    "wifi_snapshot" -> WifiNetworks.snapshot(ctx)
                    "wifi_restore" -> WifiNetworks.restore(ctx)
                    "wifi_commit" -> WifiNetworks.commit(ctx)
                    else -> throw IllegalArgumentException(method)
                }
                return Bundle().apply { putString("output", out) }
            } catch (e: Exception) {
                // the reason goes back to Sentinel (an exception would reach it without its message)
                Log.w(TAG, "$method failed", e)
                if (e is IllegalArgumentException && e.message == method) throw e
                return Bundle().apply { putString("error", e.message ?: e.javaClass.simpleName) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        if (method == "stack_sample" || method == "stack_dump") return stack(method, extras ?: Bundle())
        if (method.startsWith("files_")) {
            val a = extras ?: Bundle()
            val token = Binder.clearCallingIdentity()
            try {
                return when (method) {
                    "files_op" -> Bundle().apply { putString("output", Files.op(org.json.JSONObject(arg ?: "{}"))) }
                    "files_thumb" -> Bundle().apply {
                        Files.thumb(a.getString("path") ?: "/", a.getInt("size", 256).coerceIn(32, 1024))?.let { putByteArray("data", it) }
                    }
                    "files_read" -> {
                        @Suppress("DEPRECATION")
                        val out = a.getParcelable<android.os.ParcelFileDescriptor>("out") ?: throw IllegalArgumentException("out")
                        Files.read(a.getStringArray("paths")?.toList() ?: emptyList(), a.getBoolean("zip"), out)
                        Bundle().apply { putString("output", "ok") }
                    }
                    "files_write" -> {
                        @Suppress("DEPRECATION")
                        val input = a.getParcelable<android.os.ParcelFileDescriptor>("in") ?: throw IllegalArgumentException("in")
                        Bundle().apply { putString("output", Files.write(a.getString("path") ?: "", a.getLong("size"), a.getString("mode") ?: "fail", input)) }
                    }
                    else -> throw IllegalArgumentException(method)
                }
            } catch (e: Exception) {
                if (e is IllegalArgumentException && e.message == method) throw e
                if (e !is Files.Fail) Log.w(TAG, "$method failed", e)
                return Bundle().apply { putString("error", e.message ?: e.javaClass.simpleName) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        if (method.startsWith("screen_")) {
            val token = Binder.clearCallingIdentity()
            try {
                val out = when (method) {
                    "screen_start" -> ScreenStream.start(context!!, extras ?: Bundle())
                    "screen_stop" -> { ScreenStream.stop(); "stopped" }
                    "screen_input" -> ScreenStream.input(context!!, extras ?: Bundle())
                    else -> throw IllegalArgumentException(method)
                }
                return Bundle().apply { putString("output", out) }
            } catch (e: Exception) {
                if (e is IllegalArgumentException && e.message == method) throw e
                Log.w(TAG, "$method failed", e)
                return Bundle().apply { putString("error", e.message ?: e.javaClass.simpleName) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        if (method != "logcat") throw IllegalArgumentException(method)
        val a = extras ?: Bundle()
        val level = a.getString("level", "W").takeIf { it in LEVELS } ?: "W"
        val lines = a.getInt("lines", 300).coerceIn(1, 5000)
        val argv = mutableListOf("/system/bin/logcat", "-d", "-v", "threadtime", "-b", "main,system,crash",
            "-t", lines.toString(), "*:$level")
        a.getString("filter")?.takeIf { it.isNotEmpty() && it.length <= 100 }?.let { argv += listOf("-e", it) }
        val token = Binder.clearCallingIdentity()
        try {
            return run(argv, a.getInt("max", MAX).coerceIn(1024, MAX))
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * Stackshot: "stack_sample" answers {"output": json} at once; "stack_dump" writes the item
     * "what" into the pipe "out" passed by Sentinel (too large for a Bundle), then closes it.
     */
    private fun stack(method: String, a: Bundle): Bundle {
        val token = Binder.clearCallingIdentity()
        try {
            if (method == "stack_sample") return Bundle().apply { putString("output", StackProbe.sample()) }
            @Suppress("DEPRECATION")
            val pfd = a.getParcelable<android.os.ParcelFileDescriptor>("out") ?: throw IllegalArgumentException("out")
            return try {
                android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                    StackProbe.dump(context!!, a.getString("what").orEmpty(), a.getLong("since"),
                        a.getInt("max", 4 shl 20).coerceIn(1024, 16 shl 20), out)
                }
                Bundle()
            } catch (e: Exception) {
                Log.w(TAG, "stack_dump ${a.getString("what")} failed", e)
                Bundle().apply { putString("error", e.message ?: e.javaClass.simpleName) }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun isSentinel(uid: Int): Boolean {
        val pm = context?.packageManager ?: return false
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        return SENTINEL in pkgs && pm.hasSigningCertificate(SENTINEL, SENTINEL_CERT, PackageManager.CERT_INPUT_SHA256)
    }

    private fun run(argv: List<String>, max: Int): Bundle {
        val out = Bundle()
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        p.outputStream.close()
        val buf = ByteArrayOutputStream()
        val reader = Thread {
            val b = ByteArray(8192)
            val input = p.inputStream
            while (true) {
                val n = input.read(b)
                if (n < 0) break
                synchronized(buf) { if (buf.size() < max) buf.write(b, 0, minOf(n, max - buf.size())) }
            }
        }.apply { start() }
        if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly()
        reader.join(2000)
        synchronized(buf) {
            out.putString("output", buf.toString(Charsets.UTF_8))
            if (buf.size() >= max) out.putBoolean("truncated", true)
        }
        out.putInt("exit", if (p.isAlive) -1 else p.exitValue())
        return out
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    private companion object {
        const val TAG = "LvsLogs"
        const val MAX = 64 * 1024
        const val SENTINEL = "org.lvs.sentinel"
        val LEVELS = setOf("V", "D", "I", "W", "E", "F")
        // SHA-256 of LVS Sentinel's release certificate
        val SENTINEL_CERT = "600bafad62d74279a49c7b2a4aa266097f278f873aa18015ef2f7c37c45065fa"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
