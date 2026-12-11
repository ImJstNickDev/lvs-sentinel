package org.lvs.logs

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.IpConfiguration
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.StaticIpConfiguration
import android.net.Uri
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcel
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi for Sentinel's commands (Citadel's Wi-Fi dialog). As the system user this needs neither
 * the location switch nor a location grant (Sentinel, as device owner, may not grant itself
 * background location), it reads the saved networks with their keys, and it may use the
 * system APIs Android's own Settings uses (IP settings, metered, auto-connect).
 *
 * scan:     {"current", "link", "visible": [{"ssid","security","bars","band","saved"}], "saved": [config…]}
 *           config: {"ssid","security","hidden","ip":{"mode","address","prefix","gateway","dns"},
 *                    "proxy":{"mode","host","port","exclude","pac"},"mac","metered","autojoin"}
 * update:   the fields of a config to change, by "ssid" (+ "password")
 * forget:   refused for the network in use unless another saved one is in range
 * snapshot / restore / commit: the failsafe (Sentinel's NetGuard). The snapshot (keys
 *           included) stays here, in this app's device-protected storage.
 * security: open | psk | sae | eap | owe.
 */
@SuppressLint("MissingPermission", "HardwareIds")   // system user; the MAC is shown in Citadel like in Settings
@Suppress("DEPRECATION")                    // SSID, connectionInfo, enableNetwork: fine for the system user
object WifiNetworks {
    private const val TAG = "LvsLogs"
    private const val WAIT_S = 8L
    private const val SNAPSHOT = "wifi-snapshot.json"

    // ---------- scan ----------

    fun scan(context: Context): String {
        val wm = wifi(context)
        fresh(context, wm)
        val saved = JSONArray()
        val savedNames = HashSet<String>()
        for (c in privileged(wm)) {
            val ssid = unquote(c.SSID) ?: continue
            if (!savedNames.add(ssid)) continue
            saved.put(describe(c))
        }
        val visible = JSONArray()
        for (r in strongest(wm).take(40)) {
            visible.put(JSONObject()
                .put("ssid", r.SSID)
                .put("security", scanSecurity(r.capabilities ?: ""))
                .put("bars", bars(wm, r.level))
                .put("band", if (r.frequency >= 5925) "6" else if (r.frequency >= 4900) "5" else "2.4")
                .put("saved", r.SSID in savedNames))
        }
        val current = current(wm)
        return JSONObject().put("current", current ?: JSONObject.NULL)
            .put("link", if (current != null) link(context, wm) else JSONObject.NULL)
            .put("private_dns", privateDns(context))
            .put("visible", visible).put("saved", saved).toString()
    }

    private fun describe(c: WifiConfiguration): JSONObject {
        val ip = JSONObject().put("mode", "dhcp")
        val ipc = ipConfiguration(c)
        val st = ipc?.staticIpConfiguration
        if (ipc != null && assignment(ipc) == "STATIC" && st != null) {
            ip.put("mode", "static")
            st.ipAddress?.let { ip.put("address", it.address.hostAddress).put("prefix", it.prefixLength) }
            st.gateway?.let { ip.put("gateway", it.hostAddress) }
            ip.put("dns", JSONArray(st.dnsServers.map { it.hostAddress }))
        }
        val proxy = JSONObject().put("mode", "none")
        val px = c.httpProxy
        if (px != null) {
            if (px.pacFileUrl != null && px.pacFileUrl != Uri.EMPTY) proxy.put("mode", "pac").put("pac", px.pacFileUrl.toString())
            else if (!px.host.isNullOrEmpty()) proxy.put("mode", "manual").put("host", px.host).put("port", px.port)
                .put("exclude", px.exclusionList.joinToString(","))
        }
        return JSONObject()
            .put("ssid", unquote(c.SSID))
            .put("security", configSecurity(c))
            .put("hidden", c.hiddenSSID)
            .put("ip", ip)
            .put("proxy", proxy)
            .put("mac", if (c.macRandomizationSetting == WifiConfiguration.RANDOMIZATION_NONE) "device" else "random")
            .put("metered", when (field<Int>(c, "meteredOverride")) { 1 -> "yes"; 2 -> "no"; else -> "auto" })
            .put("autojoin", field<Boolean>(c, "allowAutojoin") ?: true)
    }

    /** The connection in use, as Android's "Network details" shows it. */
    private fun link(context: Context, wm: WifiManager): JSONObject {
        val info = wm.connectionInfo
        val out = JSONObject()
            .put("rssi", info.rssi)
            .put("speed", info.linkSpeed)
            .put("freq", info.frequency)
            .put("mac", info.macAddress)
            .put("standard", info.wifiStandard)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        val lp = net?.let { cm.getLinkProperties(it) } ?: return out
        lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.let {
            out.put("ipv4", it.address.hostAddress).put("prefix", it.prefixLength)
        }
        out.put("ipv6", JSONArray(lp.linkAddresses.filter { it.address !is Inet4Address }.map { it.address.hostAddress }))
        lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.let { out.put("gateway", it.gateway!!.hostAddress) }
        out.put("dns", JSONArray(lp.dnsServers.map { it.hostAddress }))
        lp.domains?.let { out.put("domains", it) }
        out.put("private_dns_active", lp.isPrivateDnsActive)
        val caps = cm.getNetworkCapabilities(net)
        out.put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        out.put("metered", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
        return out
    }

    /** Android's Private DNS (DNS over TLS): one setting for all networks. */
    private fun privateDns(context: Context): JSONObject {
        val mode = Settings.Global.getString(context.contentResolver, "private_dns_mode") ?: "opportunistic"
        return JSONObject().put("mode", if (mode == "hostname") "hostname" else if (mode == "off") "off" else "auto")
            .put("host", Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty())
    }

    // ---------- update ----------

    fun update(context: Context, args: JSONObject): String {
        val wm = wifi(context)
        val ssid = args.getString("ssid")
        val c = privileged(wm).firstOrNull { unquote(it.SSID) == ssid } ?: throw IllegalArgumentException("network not saved: $ssid")
        val security = configSecurity(c)
        args.optString("password").takeIf { it.isNotEmpty() }?.let {
            if (security != "psk" && security != "sae") throw IllegalArgumentException("this network has no password")
            if (it.length !in 8..63) throw IllegalArgumentException("password: 8 to 63 characters")
            c.preSharedKey = "\"" + it + "\""
        }
        if (args.has("hidden")) c.hiddenSSID = args.getBoolean("hidden")
        if (args.has("ip") || args.has("proxy")) {
            val old = ipConfiguration(c)
            val b = IpConfiguration.Builder()
            val ipMode = args.optString("ip", if (old != null && assignment(old) == "STATIC") "static" else "dhcp")
            if (ipMode == "static") {
                val st = if (args.has("ip")) staticIp(args) else old?.staticIpConfiguration
                    ?: throw IllegalArgumentException("static IP without an address")
                b.setStaticIpConfiguration(st)
            } else if (ipMode != "dhcp") throw IllegalArgumentException("ip: dhcp or static")
            val proxy = if (args.has("proxy")) proxy(args) else c.httpProxy
            if (proxy != null) b.setHttpProxy(proxy)
            c.setIpConfiguration(b.build())
        }
        when (args.optString("mac")) {
            "device" -> c.macRandomizationSetting = WifiConfiguration.RANDOMIZATION_NONE
            "random" -> if (c.macRandomizationSetting == WifiConfiguration.RANDOMIZATION_NONE)
                c.macRandomizationSetting = WifiConfiguration.RANDOMIZATION_AUTO
        }
        when (args.optString("metered")) {
            "auto" -> setField(c, "meteredOverride", 0)
            "yes" -> setField(c, "meteredOverride", 1)
            "no" -> setField(c, "meteredOverride", 2)
        }
        val id = wm.updateNetwork(c)
        if (id < 0) throw IllegalStateException("Android refused the change")
        if (args.has("autojoin")) allowAutojoin(wm, id, args.getBoolean("autojoin"))
        Log.i(TAG, "wifi network updated: ${args.keys().asSequence().filter { it != "password" }.toList()}")
        return "updated"
    }

    private fun staticIp(a: JSONObject): StaticIpConfiguration {
        val address = ipv4(a.optString("address")) ?: throw IllegalArgumentException("IP address")
        val prefix = a.optInt("prefix", -1).takeIf { it in 1..32 } ?: throw IllegalArgumentException("prefix length")
        val b = StaticIpConfiguration.Builder()
            .setIpAddress(LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
                .newInstance(address, prefix))
        a.optString("gateway").takeIf { it.isNotEmpty() }?.let { b.setGateway(ipv4(it) ?: throw IllegalArgumentException("gateway")) }
        val dns = a.optJSONArray("dns") ?: JSONArray()
        b.setDnsServers((0 until dns.length()).map { dns.optString(it) }.filter { it.isNotEmpty() }
            .map { InetAddresses.parseNumericAddress(it) })
        return b.build()
    }

    private fun proxy(a: JSONObject): ProxyInfo? = when (a.optString("proxy")) {
        "none" -> null
        "manual" -> {
            val host = a.optString("proxy_host").takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("proxy host")
            val port = a.optInt("proxy_port", -1).takeIf { it in 1..65535 } ?: throw IllegalArgumentException("proxy port")
            ProxyInfo.buildDirectProxy(host, port, a.optString("proxy_exclude").split(",").map { it.trim() }.filter { it.isNotEmpty() })
        }
        "pac" -> ProxyInfo.buildPacProxy(Uri.parse(a.optString("proxy_pac").takeIf { it.startsWith("http") }
            ?: throw IllegalArgumentException("PAC address")))
        else -> throw IllegalArgumentException("proxy: none, manual or pac")
    }

    private fun ipv4(s: String): InetAddress? =
        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(s)) InetAddresses.parseNumericAddress(s).takeIf { it is Inet4Address } else null

    // ---------- forget ----------

    /** Removes the saved network; the one in use only if another saved network is in range. */
    fun forget(context: Context, ssid: String): String {
        val wm = wifi(context)
        val configs = privileged(wm).filter { unquote(it.SSID) == ssid }
        if (configs.isEmpty()) throw IllegalArgumentException("network not saved: $ssid")
        var next: String? = null
        if (current(wm) == ssid) {
            fresh(context, wm)
            val saved = privileged(wm).mapNotNull { unquote(it.SSID) }.filter { it != ssid }.toSet()
            next = strongest(wm).firstOrNull { it.SSID in saved && bars(wm, it.level) >= 1 }?.SSID
                ?: throw IllegalStateException("it is the network in use and no other saved network is in range: the tablet would go offline")
        }
        for (c in configs) wm.removeNetwork(c.networkId)
        return if (next != null) "forgotten; moving to $next" else "forgotten"
    }

    // ---------- failsafe ----------

    /** Saves the networks as they are now, unless a snapshot is already waiting (that one is older). */
    fun snapshot(context: Context): String {
        val f = file(context)
        if (f.exists()) return "kept"
        val wm = wifi(context)
        val items = JSONArray()
        for (c in privileged(wm)) {
            val p = Parcel.obtain()
            try {
                p.writeParcelable(c, 0)
                items.put(JSONObject().put("p", Base64.encodeToString(p.marshall(), Base64.NO_WRAP))
                    .put("autojoin", field<Boolean>(c, "allowAutojoin") ?: true))
            } finally {
                p.recycle()
            }
        }
        val cur = wm.connectionInfo?.networkId ?: -1
        val curKey = privileged(wm).firstOrNull { it.networkId == cur }?.key
        val tmp = File(f.path + ".tmp")
        tmp.writeText(JSONObject().put("at", System.currentTimeMillis()).put("current", curKey ?: JSONObject.NULL)
            .put("items", items).toString())
        if (!tmp.renameTo(f)) throw IllegalStateException("snapshot not saved")
        Log.i(TAG, "wifi snapshot: ${items.length()} networks")
        return "saved"
    }

    /** Puts the saved networks back as in the snapshot and reconnects to the one in use then. */
    fun restore(context: Context): String {
        val f = file(context)
        if (!f.exists()) return "nothing to restore"
        val snap = JSONObject(f.readText())
        val wm = wifi(context)
        val now = privileged(wm).associateBy { it.key }
        val keep = HashSet<String>()
        var reconnect = -1
        val items = snap.getJSONArray("items")
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val bytes = Base64.decode(it.getString("p"), Base64.NO_WRAP)
            val p = Parcel.obtain()
            val c = try {
                p.unmarshall(bytes, 0, bytes.size); p.setDataPosition(0)
                p.readParcelable(WifiConfiguration::class.java.classLoader, WifiConfiguration::class.java)
                    ?: throw IllegalStateException("snapshot unreadable")
            } finally {
                p.recycle()
            }
            keep += c.key
            val existing = now[c.key]
            c.networkId = existing?.networkId ?: -1
            val id = if (existing != null) wm.updateNetwork(c) else wm.addNetwork(c)
            if (id < 0) { Log.w(TAG, "restore: ${c.SSID} refused"); continue }
            allowAutojoin(wm, id, it.optBoolean("autojoin", true))
            if (c.key == snap.optString("current")) reconnect = id
        }
        for ((key, c) in now) if (key !in keep) wm.removeNetwork(c.networkId)
        if (reconnect >= 0) wm.enableNetwork(reconnect, true)
        f.delete()
        Log.w(TAG, "wifi restored from the snapshot of ${snap.optLong("at")}")
        return "restored"
    }

    fun commit(context: Context): String {
        file(context).delete()
        return "ok"
    }

    // ---------- helpers ----------

    private fun wifi(context: Context): WifiManager {
        val wm = context.getSystemService(WifiManager::class.java)
        if (!wm.isWifiEnabled) throw IllegalStateException("Wi-Fi is off")
        return wm
    }

    private fun file(context: Context) = File(context.createDeviceProtectedStorageContext().filesDir, SNAPSHOT)

    @Suppress("UNCHECKED_CAST")
    private fun privileged(wm: WifiManager): List<WifiConfiguration> =
        (WifiManager::class.java.getMethod("getPrivilegedConfiguredNetworks").invoke(wm) as List<WifiConfiguration>?).orEmpty()

    private fun allowAutojoin(wm: WifiManager, id: Int, on: Boolean) {
        WifiManager::class.java.getMethod("allowAutojoin", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(wm, id, on)
    }

    private fun ipConfiguration(c: WifiConfiguration): IpConfiguration? =
        WifiConfiguration::class.java.getMethod("getIpConfiguration").invoke(c) as IpConfiguration?

    private fun assignment(ipc: IpConfiguration): String =
        (IpConfiguration::class.java.getMethod("getIpAssignment").invoke(ipc) as Enum<*>).name

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(c: WifiConfiguration, name: String): T? = try {
        WifiConfiguration::class.java.getField(name).get(c) as T
    } catch (e: ReflectiveOperationException) {
        null
    }

    private fun setField(c: WifiConfiguration, name: String, value: Any) {
        WifiConfiguration::class.java.getField(name).set(c, value)
    }

    private fun current(wm: WifiManager): String? =
        unquote(wm.connectionInfo?.ssid)?.takeIf { it != WifiManager.UNKNOWN_SSID }

    private fun strongest(wm: WifiManager): List<ScanResult> {
        val best = LinkedHashMap<String, ScanResult>()
        for (r in wm.scanResults) {
            val ssid = r.SSID
            if (ssid.isNullOrEmpty()) continue
            val prev = best[ssid]
            if (prev == null || r.level > prev.level) best[ssid] = r
        }
        return best.values.sortedByDescending { it.level }
    }

    private fun bars(wm: WifiManager, level: Int) = wm.calculateSignalLevel(level) * 4 / wm.maxSignalLevel.coerceAtLeast(1)

    /** Asks for a scan and waits for its results (if Android refuses, the last ones are used). */
    private fun fresh(context: Context, wm: WifiManager) {
        val thread = HandlerThread("lvs-wifi-scan").apply { start() }
        val done = CountDownLatch(1)
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { done.countDown() }
        }
        context.registerReceiver(rx, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), null,
            Handler(thread.looper), Context.RECEIVER_EXPORTED)
        try {
            if (wm.startScan()) done.await(WAIT_S, TimeUnit.SECONDS) else Log.i(TAG, "wifi scan refused: last results")
        } finally {
            context.unregisterReceiver(rx)
            thread.quitSafely()
        }
    }

    private fun unquote(s: String?): String? {
        if (s.isNullOrEmpty()) return null
        return if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s.substring(1, s.length - 1) else s
    }

    private fun scanSecurity(caps: String) = when {
        "EAP" in caps -> "eap"
        "PSK" in caps -> "psk"           // WPA2, or WPA2/WPA3 transition: PSK works
        "SAE" in caps -> "sae"
        "OWE" in caps -> "owe"
        else -> "open"
    }

    private fun configSecurity(c: WifiConfiguration): String {
        val km = c.allowedKeyManagement
        return when {
            km.get(WifiConfiguration.KeyMgmt.WPA_EAP) || km.get(WifiConfiguration.KeyMgmt.IEEE8021X) -> "eap"
            km.get(WifiConfiguration.KeyMgmt.WPA_PSK) -> "psk"
            km.get(WifiConfiguration.KeyMgmt.SAE) -> "sae"
            km.get(WifiConfiguration.KeyMgmt.OWE) -> "owe"
            else -> "open"
        }
    }
}
