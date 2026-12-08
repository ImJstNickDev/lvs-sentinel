package org.lvs.sentinel

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Wire encodings and signatures of protocol v1 (lvs-citadel/docs/protocol.md). */
object B64 {
    fun enc(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun dec(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
}

fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

class VerifyException(message: String) : Exception(message)

object Envelope {
    fun publicKey(spki: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))

    /** Checks the instance signature over the raw payload bytes, then parses them. */
    fun open(envelope: JSONObject, key: PublicKey, type: String): JSONObject {
        val raw = B64.dec(envelope.getString("p"))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(key)
        verifier.update(raw)
        if (!verifier.verify(B64.dec(envelope.getString("s")))) throw VerifyException("bad signature")
        val payload = JSONObject(String(raw, Charsets.UTF_8))
        if (payload.optString("t") != type) throw VerifyException("unexpected payload type")
        return payload
    }
}

/** The device key: ECDSA P-256 in the Android Keystore, never exported. */
object DeviceKey {
    private const val STORE = "AndroidKeyStore"

    private fun keystore(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

    fun create(alias: String) {
        val ks = keystore()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
        gen.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        gen.generateKeyPair()
    }

    fun private(alias: String): PrivateKey? = keystore().getKey(alias, null) as? PrivateKey

    fun publicDer(alias: String): ByteArray = keystore().getCertificate(alias).publicKey.encoded

    fun delete(alias: String) {
        val ks = keystore()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    fun sign(key: PrivateKey, data: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(data)
        return s.sign()
    }
}
