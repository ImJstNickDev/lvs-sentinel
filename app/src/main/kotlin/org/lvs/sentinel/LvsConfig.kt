package org.lvs.sentinel

import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.PublicKey

/**
 * The license document written into the system image (`lvs.json`). Its instance key is the
 * trust anchor for everything Citadel sends; the file sits on the read-only system partition.
 */
class LvsConfig(
    val license: String,
    val instance: String,
    val instanceName: String,
    val imageUrl: String,
    val instanceKey: PublicKey,
    /** The Citadel build of the image this file ships in (images built by Citadel 0.5 or later). */
    val imageBuild: Int? = null,
    val imageRelease: String? = null,
) {
    class Missing(message: String) : Exception(message)

    companion object {
        const val PATH = "/system/product/etc/lvs/lvs.json"

        @Volatile private var cached: LvsConfig? = null

        fun get(): LvsConfig = cached ?: load(File(PATH)).also { cached = it }

        fun getOrNull(): LvsConfig? = try { get() } catch (e: Exception) { null }

        fun load(file: File): LvsConfig {
            if (!file.isFile) throw Missing("no license file at ${file.path}")
            val root = JSONObject(file.readText())
            if (root.optInt("v") != 1) throw Missing("unsupported license file version")
            val spki = B64.dec(root.getString("instance_key"))
            val key = Envelope.publicKey(spki)
            val p = Envelope.open(root.getJSONObject("license"), key, "license")
            val fingerprint = sha256(spki).hex()
            if (p.getString("instance") != fingerprint) throw VerifyException("instance key does not match the license")
            val license = p.getString("license")
            if (!Regex("^\\d{4}$").matches(license)) throw VerifyException("bad license number")
            val url = p.getString("url").trimEnd('/')
            checkUrl(url)
            val image = p.optJSONObject("image")
            return LvsConfig(license, fingerprint, p.optString("name", "LVS Citadel"), url, key,
                image?.optInt("id")?.takeIf { it > 0 }, image?.optString("release")?.ifEmpty { null })
        }

        /** HTTPS only; plain HTTP is allowed for localhost (development through `adb reverse`). */
        fun checkUrl(url: String) {
            val u = URL(url)
            val local = u.host == "localhost" || u.host == "127.0.0.1"
            if (u.protocol != "https" && !(u.protocol == "http" && local)) throw VerifyException("Citadel URL must use HTTPS")
            if (u.path.isNotEmpty() && u.path != "/") throw VerifyException("Citadel URL must not have a path")
        }
    }
}
