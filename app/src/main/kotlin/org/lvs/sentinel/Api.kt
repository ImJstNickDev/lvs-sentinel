package org.lvs.sentinel

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.PrivateKey

class ApiResponse(val code: Int, val json: JSONObject?) {
    val error: String? get() = json?.optString("error")?.ifEmpty { null }
}

/** Signed requests to Citadel (protocol v1). Throws IOException on network failures. */
object Api {
    private const val MAX_REPLY = 256 * 1024

    fun post(baseUrl: String, path: String, license: String, seq: Long, body: JSONObject, key: PrivateKey): ApiResponse {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val signing = listOf("LVS1", "POST", path, license, seq.toString(), sha256(bytes).hex()).joinToString("\n")
        val signature = B64.enc(DeviceKey.sign(key, signing.toByteArray(Charsets.UTF_8)))
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "LVS-Sentinel/${BuildConfig.VERSION_NAME}")
            conn.setRequestProperty("X-LVS-License", license)
            conn.setRequestProperty("X-LVS-Seq", seq.toString())
            conn.setRequestProperty("X-LVS-Signature", signature)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val text = (if (code < 400) conn.inputStream else conn.errorStream)?.use { read(it) }
            val json = try { text?.let { JSONObject(it) } } catch (e: Exception) { null }
            return ApiResponse(code, json)
        } finally {
            conn.disconnect()
        }
    }

    private fun read(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_REPLY) throw java.io.IOException("reply too large")
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
