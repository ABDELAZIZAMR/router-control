package com.zizo.zyxel

import java.security.KeyFactory
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for the Zyxel login protocol.
 *
 * Fixes versus the known implementation (per spec):
 *  - IV is exactly 16 bytes (not 32).
 *  - The sessionkey obtained at login is sent with every DAL read
 *    (handled in [ZyxelClient]).
 *
 * Nothing in here logs keys, IVs, passwords or session keys.
 */
object Crypto {
    private val random = SecureRandom()

    /** Random AES-256 key: exactly 32 bytes. */
    fun newAesKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    /** Random IV: exactly 16 bytes. */
    fun newIv(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    // Pure-Kotlin Base64: java.util.Base64 needs API 26+, but minSdk is 24
    // (found by emulator test on API 24: NoClassDefFoundError crash).
    private const val B64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun b64(data: ByteArray): String {
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            out.append(B64_ALPHABET[b0 shr 2])
            out.append(B64_ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
            out.append(if (i + 1 < data.size) B64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)] else '=')
            out.append(if (i + 2 < data.size) B64_ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun unb64(text: String): ByteArray {
        val clean = text.trim().replace("\\s".toRegex(), "")
        require(clean.length % 4 == 0) { "Invalid base64 length" }
        val out = mutableListOf<Byte>()
        var i = 0
        while (i < clean.length) {
            val chunk = clean.substring(i, i + 4)
            val pad = chunk.count { it == '=' }
            require(pad <= 2) { "Invalid base64 padding" }
            val v = IntArray(4) { idx ->
                val c = chunk[idx]
                if (c == '=') 0 else B64_ALPHABET.indexOf(c).also {
                    require(it >= 0) { "Invalid base64 character" }
                }
            }
            out.add(((v[0] shl 2) or (v[1] shr 4)).toByte())
            if (pad < 2) out.add((((v[1] and 0x0F) shl 4) or (v[2] shr 2)).toByte())
            if (pad < 1) out.add((((v[2] and 0x03) shl 6) or v[3]).toByte())
            i += 4
        }
        return out.toByteArray()
    }

    fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        require(key.size == 32) { "AES key must be 32 bytes" }
        require(iv.size == 16) { "IV must be 16 bytes" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    /**
     * Decrypts AES/CBC/PKCS5. If the router returns an IV longer than
     * 16 bytes, only the first 16 are used (per spec).
     */
    fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, cipherText: ByteArray): ByteArray {
        require(key.size == 32) { "AES key must be 32 bytes" }
        require(iv.size >= 16) { "IV must be at least 16 bytes" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv.copyOf(16))
        )
        return cipher.doFinal(cipherText)
    }

    /** RSA/PKCS1 v1.5 encryption with the router public key. */
    fun rsaEncrypt(publicKey: PublicKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(plain)
    }

    /**
     * Parses a PEM RSA public key as returned by /getRSAPublickKey.
     * Accepts both SubjectPublicKeyInfo ("BEGIN PUBLIC KEY") and
     * PKCS#1 ("BEGIN RSA PUBLIC KEY"), wrapping the latter into SPKI.
     */
    fun parseRsaPublicKey(pem: String): PublicKey {
        val body = pem
            .replace("-----BEGIN RSA PUBLIC KEY-----", "")
            .replace("-----END RSA PUBLIC KEY-----", "")
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .trim()
        val der = unb64(body)
        val keyFactory = KeyFactory.getInstance("RSA")
        return try {
            keyFactory.generatePublic(X509EncodedKeySpec(der))
        } catch (e: Exception) {
            // Assume PKCS#1 RSAPublicKey; wrap into SubjectPublicKeyInfo.
            keyFactory.generatePublic(X509EncodedKeySpec(wrapPkcs1AsSpki(der)))
        }
    }

    /** Builds SubjectPublicKeyInfo DER around a PKCS#1 RSAPublicKey. */
    internal fun wrapPkcs1AsSpki(pkcs1: ByteArray): ByteArray {
        // AlgorithmIdentifier: SEQUENCE { OID 1.2.840.113549.1.1.1, NULL }
        val algId = byteArrayOf(
            0x30, 0x0D,
            0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(),
            0x0D, 0x01, 0x01, 0x01,
            0x05, 0x00
        )
        val bitString = derWrap(0x03, byteArrayOf(0x00) + pkcs1)
        return derWrap(0x30, algId + bitString)
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val len = content.size
        val header = when {
            len < 128 -> byteArrayOf(tag.toByte(), len.toByte())
            len < 256 -> byteArrayOf(tag.toByte(), 0x81.toByte(), len.toByte())
            else -> byteArrayOf(
                tag.toByte(), 0x82.toByte(),
                (len shr 8).toByte(), (len and 0xFF).toByte()
            )
        }
        return header + content
    }
}
