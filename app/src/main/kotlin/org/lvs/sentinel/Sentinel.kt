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
        data class Network(val url: String, val code: String) : Result()
        data class Server(val code: Int, val url: String) : Result()
        data class BadReply(val url: String) : Result()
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
                        Log.w(TAG, "activation reply rejected", e); return Result.BadReply(url)
                    }
                    if (p.getString("license") != license || p.getString("instance") != config.instance || p.getLong("req") != 1L) {
                        return Result.BadReply(url)
                    }
                    val old = store.keyAlias
                    store.saveActivation(alias, p.getString("state"), p.getLong("seq"), clampInterval(p.optInt("interval")),
                        p.getString("unlock_secret"))
                    keep = true
                    Pin.save(store, p.optJSONObject("pin"))
                    // requests made for an earlier activation of this license are not replayed
                    store.saveMaintRemoteId(p.optJSONObject("maintenance")?.optLong("id") ?: 0)
                    if (old != null && old != alias) DeviceKey.delete(old)
                    Log.i(TAG, "activated license $license")
                    return Result.Ok
                }
                r.code == 403 && r.error == "revoked" -> return Result.Revoked
                r.code == 403 -> return Result.InvalidCode
                r.code == 429 -> return Result.Throttled
                else -> return Result.Server(r.code, url)
            }
        } catch (e: IOException) {
            Log.w(TAG, "activation: network", e)
            return Result.Network(url, Diagnosis.of(context, e))
        } finally {
            if (!keep) DeviceKey.delete(alias)
        }
    }

    /** One check-in. Returns the delay in seconds before the next one. */
    @Synchronized             // the periodic job and the live channel may ask at the same time
    fun checkin(context: Context): Long {
        val store = Store(context)
        val config = LvsConfig.getOrNull()
        val alias = store.keyAlias
        if (config == null || !store.activated || alias == null) return 0
        val key = DeviceKey.private(alias) ?: run { store.saveFailure("device key missing"); return backoff(store) }
        val seq = store.nextSeq()
        Apps.selfUpdateResult(context)
        Commands.interrupted(store)
        // a new Citadel address (command or tablet) is tried once; kept only if Citadel answers there
        val candidate = store.urlCandidate
        val candidateId = store.urlCandidateId
        val results = store.cmdResults
        val sent = (0 until results.length()).mapNotNull { results.optJSONObject(it)?.optLong("id") }.toSet()
        if (candidate != null && candidateId > 0) results.put(JSONObject().put("id", candidateId).put("ok", true))
        fun candidateFailed(why: String): Long? {
            if (candidate == null) return null
            store.saveUrlCandidate(null, 0)
            if (candidateId > 0) store.addCmdResult(candidateId, false, "new address not reachable: $why")
            Log.w(TAG, "new Citadel address $candidate refused: $why")
            return 3
        }
        return try {
            val body = JSONObject().put("status", DeviceStatus.collect(context, store))
            if (results.length() > 0) body.put("results", results)
            val apps = Apps.changed(context, store)
            if (apps != null) body.put("apps", apps.first)
            val r = Api.post(candidate ?: url(store, config), "/api/v1/checkin", config.license, seq, body, key)
            when (r.code) {
                200 -> {
                    val p = try {
                        Envelope.open(r.json!!.getJSONObject("state"), config.instanceKey, "state").also {
                            if (it.getString("license") != config.license || it.getString("instance") != config.instance ||
                                it.getLong("req") != seq || it.getLong("seq") < store.stateSeq
                            ) throw VerifyException("state does not match this request")
                        }
                    } catch (e: Exception) {
                        candidateFailed("not this Citadel")?.let { return it }
                        throw e
                    }
                    if (candidate != null) {
                        store.saveUrlOverride(if (candidate == config.imageUrl) null else candidate)
                        store.saveUrlCandidate(null, 0)
                        Log.i(TAG, "Citadel address changed to $candidate")
                    }
                    store.removeCmdResults(sent)
                    if (apps != null) store.saveAppsHash(apps.second)
                    val interval = clampInterval(p.optInt("interval"))
                    store.saveState(p.getString("state"), p.getLong("seq"), interval)
                    Pin.save(store, p.optJSONObject("pin"))
                    RevocationLock.sync(context)
                    // after a change, check in again soon so that Citadel sees it
                    val maint = Maintenance.fromCitadel(context, p.optJSONObject("maintenance"))
                    val kiosk = Kiosk.fromCitadel(context, p.optJSONObject("kiosk"))
                    val confirmed = NetGuard.confirm(context)            // Citadel answered: Wi-Fi changes hold
                    val cmds = Commands.run(context, p.optJSONArray("commands"))
                    var next = if (maint || kiosk || cmds || confirmed || store.urlCandidate != null) 5L else interval.toLong()
                    if (NetGuard.until(context) > 0) next = minOf(next, 30L)   // a Wi-Fi change waits for a check-in
                    if (RevocationLock.revoked(context)) next = minOf(next, 60L)   // a locked tablet asks often
                    Log.i(TAG, "check-in ok: state=${p.getString("state")} seq=${p.getLong("seq")} next=${next}s")
                    Commands.powerAction(context)
                    next
                }
                409 -> {
                    store.resyncSeq(r.json?.optLong("last") ?: seq)
                    store.saveFailure("request counter resynchronised")
                    5
                }
                else -> {
                    candidateFailed("HTTP ${r.code}")?.let { return it }
                    store.saveFailure(Diagnosis.http(r.code, r.error))
                    Log.w(TAG, "check-in failed: HTTP ${r.code} ${r.error}")
                    backoff(store)
                }
            }
        } catch (e: IOException) {
            candidateFailed(e.message ?: "network")?.let { return it }
            store.saveFailure(Diagnosis.of(context, e))
            Log.w(TAG, "check-in: network ${e.javaClass.simpleName} ${e.message}")
            backoff(store)
        } catch (e: Exception) {
            store.saveFailure("reply")
            Log.w(TAG, "check-in: bad reply", e)
            backoff(store)
        }
    }

    private fun clampInterval(seconds: Int) = if (seconds <= 0) Store.DEFAULT_INTERVAL else seconds.coerceIn(60, 86_400)

    /** 30 s, 1 min, 2 min, … up to 30 min. */
    private fun backoff(store: Store): Long = minOf(1800L, 30L shl minOf(store.failures - 1, 6).coerceAtLeast(0))
}
