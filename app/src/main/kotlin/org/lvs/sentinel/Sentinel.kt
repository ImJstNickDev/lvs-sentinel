package org.lvs.sentinel

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.IOException

const val TAG = "LVS"
const val NETWORK_ERROR = "network"

/** Activation and check-in: the two device operations of protocol v1. */
object Sentinel {
    private val QR = Regex("^LVS1:(\\d{4}):([A-Z2-9]{26})$")

    sealed class Result {
        data object Ok : Result()
        data class WrongLicense(val scanned: String, val own: String) : Result()
        data object BadFormat : Result()
        data object NoConfig : Result()
        data object InvalidCode : Result()
        data object Revoked : Result()
        data object Throttled : Result()
        data class Network(val url: String) : Result()
        data class Server(val code: Int) : Result()
        data object BadReply : Result()
    }

    fun url(store: Store, config: LvsConfig): String = store.urlOverride ?: config.imageUrl

    /** "LVS1:0001:SECRET" from the QR code, or a license number and a typed secret. */
    fun parseCode(text: String): Pair<String, String>? {
        val m = QR.matchEntire(text.trim().uppercase()) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    fun typedCode(license: String, typed: String): String =
        "LVS1:$license:" + typed.uppercase().filter { it.isLetterOrDigit() }

    fun activate(context: Context, code: String): Result {
        val config = LvsConfig.getOrNull() ?: return Result.NoConfig
        val (license, secret) = parseCode(code) ?: return Result.BadFormat
        if (license != config.license) return Result.WrongLicense(license, config.license)
        val store = Store(context)
        val alias = "lvs-device-" + System.currentTimeMillis()
        val url = url(store, config)
        var keep = false
        try {
            DeviceKey.create(alias)
            val body = JSONObject()
                .put("license", license).put("secret", secret)
                .put("device_key", B64.enc(DeviceKey.publicDer(alias)))
                .put("device", DeviceStatus.info())
            val r = Api.post(url, "/api/v1/activate", license, 1, body, DeviceKey.private(alias)!!)
            when {
                r.code == 200 -> {
                    val p = try {
                        Envelope.open(r.json!!.getJSONObject("activation"), config.instanceKey, "activation")
                    } catch (e: Exception) {
                        Log.w(TAG, "activation reply rejected", e); return Result.BadReply
                    }
                    if (p.getString("license") != license || p.getString("instance") != config.instance || p.getLong("req") != 1L) {
                        return Result.BadReply
                    }
                    val old = store.keyAlias
                    store.saveActivation(alias, p.getString("state"), p.getLong("seq"), clampInterval(p.optInt("interval")),
                        p.getString("unlock_secret"))
                    keep = true
                    if (old != null && old != alias) DeviceKey.delete(old)
                    Log.i(TAG, "activated license $license")
                    return Result.Ok
                }
                r.code == 403 && r.error == "revoked" -> return Result.Revoked
                r.code == 403 -> return Result.InvalidCode
                r.code == 429 -> return Result.Throttled
                else -> return Result.Server(r.code)
            }
        } catch (e: IOException) {
            Log.w(TAG, "activation: network", e)
            return Result.Network(url)
        } finally {
            if (!keep) DeviceKey.delete(alias)
        }
    }

    /** One check-in. Returns the delay in seconds before the next one. */
    fun checkin(context: Context): Long {
        val store = Store(context)
        val config = LvsConfig.getOrNull()
        val alias = store.keyAlias
        if (config == null || !store.activated || alias == null) return 0
        val key = DeviceKey.private(alias) ?: run { store.saveFailure("device key missing"); return backoff(store) }
        val seq = store.nextSeq()
        return try {
            val body = JSONObject().put("status", DeviceStatus.collect(context, store))
            val r = Api.post(url(store, config), "/api/v1/checkin", config.license, seq, body, key)
            when (r.code) {
                200 -> {
                    val p = Envelope.open(r.json!!.getJSONObject("state"), config.instanceKey, "state")
                    if (p.getString("license") != config.license || p.getString("instance") != config.instance ||
                        p.getLong("req") != seq || p.getLong("seq") < store.stateSeq
                    ) throw VerifyException("state does not match this request")
                    val interval = clampInterval(p.optInt("interval"))
                    store.saveState(p.getString("state"), p.getLong("seq"), interval)
                    Log.i(TAG, "check-in ok: state=${p.getString("state")} seq=${p.getLong("seq")} next=${interval}s")
                    interval.toLong()
                }
                409 -> {
                    store.resyncSeq(r.json?.optLong("last") ?: seq)
                    store.saveFailure("request counter resynchronised")
                    5
                }
                else -> {
                    store.saveFailure("HTTP ${r.code}" + (r.error?.let { " $it" } ?: ""))
                    Log.w(TAG, "check-in failed: HTTP ${r.code} ${r.error}")
                    backoff(store)
                }
            }
        } catch (e: IOException) {
            store.saveFailure(NETWORK_ERROR)
            Log.w(TAG, "check-in: network ${e.message}")
            backoff(store)
        } catch (e: Exception) {
            store.saveFailure("bad reply: ${e.message}")
            Log.w(TAG, "check-in: bad reply", e)
            backoff(store)
        }
    }

    private fun clampInterval(seconds: Int) = if (seconds <= 0) Store.DEFAULT_INTERVAL else seconds.coerceIn(60, 86_400)

    /** 30 s, 1 min, 2 min, … up to 30 min. */
    private fun backoff(store: Store): Long = minOf(1800L, 30L shl minOf(store.failures - 1, 6).coerceAtLeast(0))
}
