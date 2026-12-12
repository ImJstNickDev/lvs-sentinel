package org.lvs.sentinel

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLHandshakeException

class DiagnosisTest {
    private fun tls(cause: Throwable) = SSLHandshakeException("handshake").apply { initCause(cause) }

    @Test
    fun classifiesNetworkFailures() {
        assertEquals("offline", Diagnosis.kindOf(UnknownHostException("x"), online = false, year = 2026))
        assertEquals("dns", Diagnosis.kindOf(UnknownHostException("citadel.example"), true, 2026))
        assertEquals("timeout", Diagnosis.kindOf(SocketTimeoutException(), true, 2026))
        assertEquals("refused", Diagnosis.kindOf(ConnectException("refused"), true, 2026))
        assertEquals("tls", Diagnosis.kindOf(tls(CertPathValidatorException("untrusted")), true, 2026))
        assertEquals("other", Diagnosis.kindOf(IOException("odd"), true, 2026))
    }

    @Test
    fun aWrongClockIsNotACertificateProblem() {
        val notYet = tls(CertificateNotYetValidException("not yet valid"))
        assertEquals("clock", Diagnosis.kindOf(notYet, true, 1970))
        assertEquals("tls", Diagnosis.kindOf(notYet, true, 2026))
    }

    @Test
    fun httpCodes() {
        assertEquals("http:502", Diagnosis.http(502, null))
        assertEquals("http:403 revoked", Diagnosis.http(403, "revoked"))
    }
}
