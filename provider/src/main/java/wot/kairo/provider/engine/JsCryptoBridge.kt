package wot.kairo.provider.engine

import android.util.Base64
import android.util.Log
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Keep
object JsCryptoBridge {
    private const val TAG = "JsCryptoBridge"
    private const val VIDCLOUD_GATEWAY = "https://s.vidcloud.se"
    private const val ANIEMBED_ORIGIN = "https://aniembed.se"
    private const val ANIEMBED_REFERER = "https://aniembed.se/"
    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val random = SecureRandom()

    @Keep
    fun resolveAnmx(episodeId: Double): String {
        val epIdLong = episodeId.toLong()
        if (epIdLong <= 0L) return "[]"
        return runCatching { resolveAnmxInternal(epIdLong) }
            .onFailure { Log.w(TAG, "resolveAnmx($epIdLong) failed: ${it.message}") }
            .getOrDefault("[]")
    }

    internal fun resolveAnmxInternal(episodeId: Long): String {
        val gwHeaders = mapOf(
            "Origin" to ANIEMBED_ORIGIN,
            "Referer" to ANIEMBED_REFERER,
            "User-Agent" to KinomiHttp.DEFAULT_USER_AGENT
        )
        val (bootCode, bootBuf) = KinomiHttp.getBytes("$VIDCLOUD_GATEWAY/i/1448b", gwHeaders, timeoutSec = 15L)
        if (bootCode !in 200..299 || bootBuf.isEmpty()) {
            throw IllegalStateException("Vidcloud boot HTTP $bootCode")
        }
        val bootJson = JSONObject(String(extractPngChunk(bootBuf, "pbCf"), Charsets.UTF_8))
        val pubRaw = b64UrlDecode(bootJson.getString("publicKey"))
        val chal = b64UrlDecode(bootJson.getString("challenge"))
        val epoch = bootJson.getLong("epoch")
        val bootTime = bootJson.getLong("time")
        if (pubRaw.size != 65 || pubRaw[0] != 0x04.toByte() || chal.size != 16) {
            throw IllegalStateException("Invalid Vidcloud bootstrap key/challenge")
        }

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), random)
        val kp = kpg.generateKeyPair()
        val myEcPub = kp.public as ECPublicKey
        val ecParams = myEcPub.params

        val serverPoint = ECPoint(
            BigInteger(1, pubRaw.copyOfRange(1, 33)),
            BigInteger(1, pubRaw.copyOfRange(33, 65))
        )
        val serverPubKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(serverPoint, ecParams))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(kp.private)
        ka.doPhase(serverPubKey, true)
        val shared = ka.generateSecret()

        val prk = hmacSha256(chal, shared)
        val info = "vhost/runtime/v2:POST:/i/1448x\u0001".toByteArray(Charsets.ISO_8859_1)
        val aesKey = hmacSha256(prk, info)

        val myPub = ByteArray(65)
        myPub[0] = 0x04
        toFixed32(myEcPub.w.affineX).copyInto(myPub, destinationOffset = 1)
        toFixed32(myEcPub.w.affineY).copyInto(myPub, destinationOffset = 33)

        val aad = ByteBuffer.allocate(4 + 4 + 8 + 2 + myPub.size + 2).order(ByteOrder.BIG_ENDIAN).apply {
            put("VHR2".toByteArray(Charsets.US_ASCII))
            put(byteArrayOf(2, 0, 0, 0))
            putLong(epoch)
            putShort(myPub.size.toShort())
            put(myPub)
            putShort(0)
        }.array()

        val iv = ByteArray(12).also { random.nextBytes(it) }
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        val originBytes = ANIEMBED_ORIGIN.toByteArray(Charsets.UTF_8)

        val plaintext = ByteBuffer.allocate(1 + 8 + 8 + 16 + 2 + originBytes.size + chal.size)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(1.toByte())
                putLong(episodeId)
                putLong(bootTime)
                put(nonce)
                putShort(originBytes.size.toShort())
                put(originBytes)
                put(chal)
            }.array()

        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        encCipher.updateAAD(aad)
        val encWithTag = encCipher.doFinal(plaintext)

        val reqBody = ByteArrayOutputStream(aad.size + iv.size + encWithTag.size).apply {
            write(aad)
            write(iv)
            write(encWithTag)
        }.toByteArray()

        val (xCode, xBuf) = KinomiHttp.postBytes(
            url = "$VIDCLOUD_GATEWAY/i/1448x",
            headers = gwHeaders,
            body = reqBody,
            contentType = "application/octet-stream",
            timeoutSec = 15L
        )
        if (xCode !in 200..299 || xBuf.isEmpty()) {
            throw IllegalStateException("Vidcloud exchange HTTP $xCode")
        }

        val env = extractPngChunk(xBuf, "vpAg")
        if (env.size < 33 ||
            env[0] != 'V'.code.toByte() ||
            env[1] != 'H'.code.toByte() ||
            env[2] != 'S'.code.toByte() ||
            env[3] != '2'.code.toByte() ||
            env[4] != 2.toByte()
        ) {
            throw IllegalStateException("Invalid Vidcloud response envelope")
        }

        val decIv = env.copyOfRange(5, 17)
        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, decIv))
        decCipher.updateAAD(env.copyOfRange(0, 5))
        val decrypted = decCipher.doFinal(env, 17, env.size - 17)
        if (decrypted.size < 5) {
            throw IllegalStateException("Truncated Vidcloud decrypted payload")
        }

        val unmasked = unmaskXorshift32(decrypted)
        val payloadJson = JSONObject(String(unmasked, 4, unmasked.size - 4, Charsets.UTF_8))
        return payloadJson.optJSONArray("p")?.toString() ?: "[]"
    }

    internal fun extractPngChunk(blob: ByteArray, targetTag: String): ByteArray {
        if (blob.size < 20) throw IllegalStateException("Invalid PNG envelope size")
        for (i in 0 until 8) {
            if (blob[i] != PNG_SIG[i]) throw IllegalStateException("Invalid PNG envelope signature")
        }
        var off = 8
        while (off + 12 <= blob.size) {
            val len = ((blob[off].toInt() and 0xFF) shl 24) or
                ((blob[off + 1].toInt() and 0xFF) shl 16) or
                ((blob[off + 2].toInt() and 0xFF) shl 8) or
                (blob[off + 3].toInt() and 0xFF)
            if (len < 0 || off + 12 + len > blob.size) {
                throw IllegalStateException("Truncated PNG envelope chunk")
            }
            val tag = String(blob, off + 4, 4, Charsets.US_ASCII)
            if (tag == targetTag) {
                return blob.copyOfRange(off + 8, off + 8 + len)
            }
            off += 12 + len
        }
        throw IllegalStateException("Missing PNG chunk $targetTag")
    }

    internal fun unmaskXorshift32(dec: ByteArray): ByteArray {
        if (dec.size < 5) return dec
        val out = dec.copyOf()
        var seed = (((out[0].toLong() and 0xFF) shl 24) or
            ((out[1].toLong() and 0xFF) shl 16) or
            ((out[2].toLong() and 0xFF) shl 8) or
            (out[3].toLong() and 0xFF)) and 0xFFFFFFFFL
        if (seed == 0L) seed = 0x9E3779B9L
        for (idx in 4 until out.size) {
            seed = (seed xor ((seed shl 13) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
            seed = (seed xor (seed ushr 17)) and 0xFFFFFFFFL
            seed = (seed xor ((seed shl 5) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
            out[idx] = (out[idx].toInt() xor ((seed ushr 24) and 0xFFL).toInt()).toByte()
        }
        return out
    }

    @Keep
    fun decryptAesCbc(b64UrlCipher: String?, keyStr: String?, ivStr: String?): String {
        if (b64UrlCipher.isNullOrBlank() || keyStr.isNullOrEmpty() || ivStr.isNullOrEmpty()) return ""
        return runCatching {
            val cipherBytes = b64UrlDecode(b64UrlCipher.trim())
            val keyRaw = keyStr.toByteArray(Charsets.UTF_8)
            val key32 = ByteArray(32)
            keyRaw.copyInto(key32, endIndex = minOf(32, keyRaw.size))
            val ivRaw = ivStr.toByteArray(Charsets.UTF_8)
            val iv16 = ByteArray(16)
            ivRaw.copyInto(iv16, endIndex = minOf(16, ivRaw.size))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), IvParameterSpec(iv16))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "decryptAesCbc failed: ${it.message}")
        }.getOrDefault("")
    }

    @Keep
    fun hmacSha256B64Url(secret: String?, data: String?): String {
        if (secret.isNullOrEmpty() || data == null) return ""
        return runCatching {
            val sig = hmacSha256(secret.toByteArray(Charsets.UTF_8), data.toByteArray(Charsets.UTF_8))
            b64UrlEncode(sig)
        }.getOrDefault("")
    }

    @Keep
    fun b64UrlEncodeStr(text: String?): String {
        if (text == null) return ""
        return b64UrlEncode(text.toByteArray(Charsets.UTF_8))
    }

    internal fun b64UrlEncode(bytes: ByteArray): String {
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    }

    internal fun b64UrlDecode(s: String): ByteArray {
        var b64 = s.replace('-', '+').replace('_', '/')
        val pad = (4 - (b64.length % 4)) % 4
        repeat(pad) { b64 += '=' }
        return Base64.decode(b64, Base64.DEFAULT)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { dst -> raw.copyInto(dst, destinationOffset = 32 - raw.size) }
        }
    }
}
