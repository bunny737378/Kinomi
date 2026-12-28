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
import java.security.MessageDigest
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

    @Keep
    fun decryptAesGcm(b64UrlCipher: String?, keyHex: String?): String {
        if (b64UrlCipher.isNullOrBlank() || keyHex.isNullOrBlank()) return ""
        return runCatching {
            val raw = b64UrlDecode(b64UrlCipher.trim())
            if (raw.size <= 28) return ""
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val keyBytes = hexToBytes(keyHex.trim())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "decryptAesGcm failed: ${it.message}")
        }.getOrDefault("")
    }

    @Keep
    fun extractWasmCustomSectionHex(wasmB64: String?, sectionName: String?): String {
        if (wasmB64.isNullOrBlank() || sectionName.isNullOrBlank()) return ""
        return runCatching {
            val wasm = Base64.decode(wasmB64, Base64.DEFAULT)
            val sec = extractWasmCustomSection(wasm, sectionName) ?: return ""
            bytesToHex(sec)
        }.onFailure {
            Log.w(TAG, "extractWasmCustomSectionHex failed: ${it.message}")
        }.getOrDefault("")
    }

    @Keep
    fun chacha20XorBase64(keyHex: String?, dataB64: String?, nonceOffset: Int, payloadOffset: Int, counter: Int): String {
        if (keyHex.isNullOrBlank() || dataB64.isNullOrBlank()) return ""
        return runCatching {
            val key = hexToBytes(keyHex.trim())
            val raw = Base64.decode(dataB64, Base64.DEFAULT)
            if (key.size != 32 || nonceOffset < 0 || nonceOffset + 12 > raw.size || payloadOffset < 0 || payloadOffset >= raw.size) {
                return ""
            }
            val nonce = raw.copyOfRange(nonceOffset, nonceOffset + 12)
            val payload = raw.copyOfRange(payloadOffset, raw.size)
            String(chacha20Xor(key, nonce, payload, counter), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "chacha20XorBase64 failed: ${it.message}")
        }.getOrDefault("")
    }

    internal fun extractWasmCustomSection(wasm: ByteArray, targetName: String): ByteArray? {
        if (wasm.size < 8 || wasm[0] != 0.toByte() || wasm[1] != 'a'.code.toByte() ||
            wasm[2] != 's'.code.toByte() || wasm[3] != 'm'.code.toByte()
        ) return null
        var pos = 8
        fun readUleb(): Int {
            var res = 0
            var shift = 0
            while (pos < wasm.size) {
                val b = wasm[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
            throw IllegalStateException("Truncated LEB128")
        }
        while (pos < wasm.size) {
            val secId = wasm[pos++].toInt() and 0xFF
            val secLen = readUleb()
            val end = pos + secLen
            if (end > wasm.size || secLen < 0) return null
            if (secId == 0) {
                val nameLen = readUleb()
                if (pos + nameLen > end) return null
                val name = String(wasm, pos, nameLen, Charsets.UTF_8)
                pos += nameLen
                if (name == targetName) {
                    return wasm.copyOfRange(pos, end)
                }
            }
            pos = end
        }
        return null
    }

    internal fun chacha20Xor(key: ByteArray, nonce: ByteArray, data: ByteArray, initialCounter: Int = 1): ByteArray {
        val out = ByteArray(data.size)
        val constants = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)
        fun readLeInt(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)
        fun rotl(v: Int, c: Int): Int = (v shl c) or (v ushr (32 - c))
        fun qr(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
            x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 16)
            x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 12)
            x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 8)
            x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 7)
        }
        val state = IntArray(16)
        val work = IntArray(16)
        val ks = ByteArray(64)
        for (i in 0 until 4) state[i] = constants[i]
        for (i in 0 until 8) state[4 + i] = readLeInt(key, i * 4)
        for (i in 0 until 3) state[13 + i] = readLeInt(nonce, i * 4)
        var counter = initialCounter
        var off = 0
        while (off < data.size) {
            state[12] = counter
            state.copyInto(work)
            repeat(10) {
                qr(work, 0, 4, 8, 12); qr(work, 1, 5, 9, 13); qr(work, 2, 6, 10, 14); qr(work, 3, 7, 11, 15)
                qr(work, 0, 5, 10, 15); qr(work, 1, 6, 11, 12); qr(work, 2, 7, 8, 13); qr(work, 3, 4, 9, 14)
            }
            for (i in 0 until 16) {
                val v = work[i] + state[i]
                ks[i * 4] = (v and 0xFF).toByte()
                ks[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
                ks[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
                ks[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
            }
            val n = minOf(64, data.size - off)
            for (i in 0 until n) {
                out[off + i] = (data[off + i].toInt() xor ks[i].toInt()).toByte()
            }
            off += 64
            counter++
        }
        return out
    }

    /**
     * Fast native SHA-256 proof-of-work + counter-mode SHA-256 XOR decryptor.
     */
    @Keep
    @JvmStatic
    fun solveSha256PowXor(
        salt: String,
        challengeHex: String,
        maxNonce: Int,
        base64Data: String,
        secret: String
    ): String {
        return runCatching {
            val target = hexToBytes(challengeHex.lowercase())
            if (target.size != 32) return ""
            val md = MessageDigest.getInstance("SHA-256")
            val saltBytes = salt.toByteArray(Charsets.UTF_8)
            var found = -1
            for (n in 0..maxNonce) {
                md.reset()
                md.update(saltBytes)
                md.update(n.toString().toByteArray(Charsets.UTF_8))
                if (md.digest().contentEquals(target)) {
                    found = n
                    break
                }
            }
            if (found < 0) return ""
            md.reset()
            val key = md.digest("$salt:$found:$secret".toByteArray(Charsets.UTF_8))
            val data = Base64.decode(base64Data, Base64.DEFAULT)
            val out = ByteArray(data.size)
            val ctrBuf = ByteArray(4)
            var off = 0
            var ctr = 0
            while (off < data.size) {
                ctrBuf[0] = ((ctr ushr 24) and 0xFF).toByte()
                ctrBuf[1] = ((ctr ushr 16) and 0xFF).toByte()
                ctrBuf[2] = ((ctr ushr 8) and 0xFF).toByte()
                ctrBuf[3] = (ctr and 0xFF).toByte()
                md.reset()
                md.update(key)
                md.update(ctrBuf)
                val block = md.digest()
                val chunk = minOf(32, data.size - off)
                for (i in 0 until chunk) {
                    out[off + i] = (data[off + i].toInt() xor block[i].toInt()).toByte()
                }
                off += 32
                ctr++
            }
            String(out, Charsets.UTF_8)
        }.getOrElse { err ->
            Log.w("JsCryptoBridge", "solveSha256PowXor failed: ${err.message}")
            ""
        }
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val len = clean.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    internal fun bytesToHex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(chars[v ushr 4])
            sb.append(chars[v and 0x0F])
        }
        return sb.toString()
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
