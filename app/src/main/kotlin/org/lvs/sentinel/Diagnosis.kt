package org.lvs.sentinel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.util.Calendar
import javax.net.ssl.SSLException

/**
 * Why Citadel could not be reached, in words a technician can act on. Failures are stored as
 * short codes (`Store.lastError`): "net:<kind>", "http:<code>[ <error>]", "reply", or free text
 * from older versions ("network" is read as "net:other").
 */
object Diagnosis {
    /** The first year a correct clock can show; earlier means the date was never set. */
    private const val SANE_YEAR = 2026

    fun of(context: Context, e: IOException): String = "net:" + kind(context, e)

    fun kind(context: Context, e: IOException): String =
        kindOf(e, online(context), Calendar.getInstance().get(Calendar.YEAR))

    /** The pure part of [kind], for tests. */
    fun kindOf(e: Throwable, online: Boolean, year: Int): String {
        if (!online) return "offline"
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        val clockWrong = year < SANE_YEAR
        val dates = chain.any { it is CertificateNotYetValidException || it is CertificateExpiredException }
        return when {
            dates || chain.any { it is CertPathValidatorException || it is SSLException } -> if (clockWrong) "clock" else "tls"
            chain.any { it is UnknownHostException } -> "dns"
            chain.any { it is SocketTimeoutException } -> "timeout"
            chain.any { it is ConnectException || it is NoRouteToHostException } -> "refused"
            else -> "other"
        }
    }

    fun http(code: Int, error: String?): String = "http:$code" + (error?.let { " $it" } ?: "")

    private fun online(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** (what happened, what to do), for the status page and the activation screen. */
    fun describe(context: Context, code: String, url: String): Pair<String, String> {
        val c = if (code == NETWORK_ERROR) "net:other" else code
        fun s(id: Int, vararg args: Any) = context.getString(id, *args)
        return when {
            c == "net:offline" -> s(R.string.diag_offline) to s(R.string.diag_offline_fix)
            c == "net:clock" -> s(R.string.diag_clock) to s(R.string.diag_clock_fix)
            c == "net:tls" -> s(R.string.diag_tls, url) to s(R.string.diag_tls_fix)
            c == "net:dns" -> s(R.string.diag_dns, url) to s(R.string.diag_dns_fix)
            c == "net:timeout" -> s(R.string.diag_timeout, url) to s(R.string.diag_unreachable_fix)
            c == "net:refused" -> s(R.string.diag_refused, url) to s(R.string.diag_unreachable_fix)
            c.startsWith("net:") -> s(R.string.diag_network, url) to s(R.string.diag_unreachable_fix)
            c.startsWith("http:403") && c.contains("revoked") -> s(R.string.diag_revoked) to s(R.string.diag_revoked_fix)
            c.startsWith("http:404") -> s(R.string.diag_not_citadel, url) to s(R.string.diag_not_citadel_fix)
            c.startsWith("http:502") || c.startsWith("http:503") || c.startsWith("http:504") ->
                s(R.string.diag_proxy, url) to s(R.string.diag_proxy_fix)
            c.startsWith("http:") -> s(R.string.diag_http, c.removePrefix("http:")) to s(R.string.diag_http_fix)
            c == "reply" || c.startsWith("bad reply") -> s(R.string.diag_reply, url) to s(R.string.diag_reply_fix)
            else -> c to ""
        }
    }
}
