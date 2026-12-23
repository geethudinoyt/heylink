package dev.heylink.app.crypto

import android.content.Context
import dev.heylink.app.crypto.HlpCrypto
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

/**
 * The device's persistent P-256 identity.
 *
 * TODO(security): move the private key into the Android Keystore. For this
 * version it lives in app-private SharedPreferences, which is only readable by
 * this app (and root).
 */
class Identity(context: Context) {
    private val keyPair: KeyPair
    val publicPoint: ByteArray
    val fingerprint: String
    val deviceId: String

    init {
        val prefs = context.applicationContext.getSharedPreferences("heylink_identity", Context.MODE_PRIVATE)
        val savedPrivate = prefs.getString(KEY_PRIVATE, null)
        val savedPublic = prefs.getString(KEY_PUBLIC, null)

        val pair: KeyPair
        if (savedPrivate != null && savedPublic != null) {
            val factory = KeyFactory.getInstance("EC")
            val privateKey = factory.generatePrivate(
                PKCS8EncodedKeySpec(Base64.getDecoder().decode(savedPrivate)),
            ) as ECPrivateKey
            val publicKey = parsePublicPoint(
                Base64.getDecoder().decode(savedPublic),
                privateKey.params,
            )
            pair = KeyPair(publicKey, privateKey)
        } else {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            pair = generator.generateKeyPair()
            prefs.edit()
                .putString(KEY_PRIVATE, Base64.getEncoder().encodeToString(pair.private.encoded))
                .putString(KEY_PUBLIC, Base64.getEncoder().encodeToString(encodePublicPoint(pair.public as ECPublicKey)))
                .apply()
        }

        keyPair = pair
        publicPoint = encodePublicPoint(pair.public as ECPublicKey)
        fingerprint = HlpCrypto.sha256Hex(publicPoint)
        deviceId = fingerprint.substring(0, 16)
    }

    /**
     * ECDH with a peer point. JCA returns the 32-byte X coordinate, which is
     * exactly what Rust p256 exposes as raw_secret_bytes().
     */
    fun ecdh(peerPoint: ByteArray): ByteArray {
        val peerKey = parsePublicPoint(peerPoint, (keyPair.public as ECPublicKey).params)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(peerKey, true)
        val secret = agreement.generateSecret()
        // JCA should already return the fixed 32-byte X coordinate; pad
        // defensively so a provider that strips leading zeros still matches
        // Rust p256's raw_secret_bytes().
        require(secret.size <= 32) { "Unexpected ECDH secret length" }
        return if (secret.size == 32) secret else ByteArray(32 - secret.size) + secret
    }

    companion object {
        private const val KEY_PRIVATE = "private_key_pkcs8"
        private const val KEY_PUBLIC = "public_point"

        /** SEC1 uncompressed point: 0x04 || X32 || Y32. */
        fun encodePublicPoint(key: ECPublicKey): ByteArray {
            val x = key.w.affineX.toFixed32()
            val y = key.w.affineY.toFixed32()
            return byteArrayOf(0x04) + x + y
        }

        fun parsePublicPoint(point: ByteArray, params: ECParameterSpec): ECPublicKey {
            require(point.size == 65 && point[0] == 0x04.toByte()) { "Invalid P-256 point" }
            val x = BigInteger(1, point.copyOfRange(1, 33))
            val y = BigInteger(1, point.copyOfRange(33, 65))

            // Reject points that are not on the curve.
            val field = params.curve.field
            val fp = field as? ECFieldFp ?: throw IllegalArgumentException("Unsupported curve field")
            val p = fp.p
            require(x >= BigInteger.ZERO && x < p && y >= BigInteger.ZERO && y < p) { "Point out of range" }
            val left = y.multiply(y).mod(p)
            val right = x.multiply(x).multiply(x)
                .add(params.curve.a.multiply(x))
                .add(params.curve.b)
                .mod(p)
            require(left == right) { "Point is not on the curve" }

            val keySpec = ECPublicKeySpec(ECPoint(x, y), params)
            return KeyFactory.getInstance("EC").generatePublic(keySpec) as ECPublicKey
        }

        private fun BigInteger.toFixed32(): ByteArray {
            val raw = toByteArray()
            val out = ByteArray(32)
            val source = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
            System.arraycopy(source, 0, out, 32 - source.size, source.size)
            return out
        }
    }
}
