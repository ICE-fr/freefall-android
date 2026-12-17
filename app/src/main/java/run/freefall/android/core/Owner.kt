package run.freefall.android.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Owner proof between this app and the brain it started (clients/core/src/owner.rs):
 * the app puts a fresh random token in the brain's environment
 * (`FREEFALL_OWNER_TOKEN`), sends a fresh nonce and HMAC-SHA256(token,
 * "freefall owner app\n" + nonce) in session.create, and the brain answers
 * HMAC-SHA256(token, "freefall owner brain\n" + nonce) in session.created.
 * Only the owner may use Drive mode or turn confirmations off.
 */
object Owner {
    const val TOKEN_ENV = "FREEFALL_OWNER_TOKEN"
    private const val APP_ROLE = "freefall owner app\n"
    private const val BRAIN_ROLE = "freefall owner brain\n"

    /** 32 random bytes as 64 lowercase hex digits (a token or a nonce). */
    fun randomHex(bytes: Int = 32): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return hex(buf)
    }

    fun proofForApp(token: String, nonce: String): String = proof(token, APP_ROLE + nonce)

    fun proofForBrain(token: String, nonce: String): String = proof(token, BRAIN_ROLE + nonce)

    private fun proof(token: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun matches(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0f])
        }
        return out.toString()
    }
}
