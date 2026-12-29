package com.zizo.zyxel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher

class CryptoTest {

    @Test
    fun aesKeyIs32BytesAndIvIs16Bytes() {
        assertEquals(32, Crypto.newAesKey().size)
        assertEquals(16, Crypto.newIv().size)
    }

    @Test
    fun keysAndIvsAreRandom() {
        assertTrue(!Crypto.newAesKey().contentEquals(Crypto.newAesKey()))
        assertTrue(!Crypto.newIv().contentEquals(Crypto.newIv()))
    }

    @Test
    fun base64VectorsAndRoundTrip() {
        // RFC 4648 vectors; implementation must not use java.util.Base64
        // (API 26+) because minSdk is 24.
        assertEquals("", Crypto.b64(ByteArray(0)))
        assertEquals("Zg==", Crypto.b64("f".toByteArray()))
        assertEquals("Zm8=", Crypto.b64("fo".toByteArray()))
        assertEquals("Zm9v", Crypto.b64("foo".toByteArray()))
        assertEquals("Zm9vYg==", Crypto.b64("foob".toByteArray()))
        assertEquals("Zm9vYmE=", Crypto.b64("fooba".toByteArray()))
        assertEquals("Zm9vYmFy", Crypto.b64("foobar".toByteArray()))
        val random = Crypto.newAesKey()
        assertArrayEquals(random, Crypto.unb64(Crypto.b64(random)))
        assertArrayEquals(
            "foobar".toByteArray(), Crypto.unb64("Zm9v\nYmFy")
        )
    }

    @Test
    fun aesCbcRoundTrip() {
        val key = Crypto.newAesKey()
        val iv = Crypto.newIv()
        val plain = """{"Input_Account":"admin"}""".toByteArray(Charsets.UTF_8)
        val ct = Crypto.aesCbcEncrypt(key, iv, plain)
        assertArrayEquals(plain, Crypto.aesCbcDecrypt(key, iv, ct))
    }

    @Test
    fun decryptUsesFirst16BytesOfLongIv() {
        val key = Crypto.newAesKey()
        val iv = Crypto.newIv()
        val plain = "hello router".toByteArray(Charsets.UTF_8)
        val ct = Crypto.aesCbcEncrypt(key, iv, plain)
        val longIv = iv + ByteArray(16) { 7 }
        assertEquals(32, longIv.size)
        assertArrayEquals(plain, Crypto.aesCbcDecrypt(key, longIv, ct))
    }

    @Test
    fun rsaPkcs1EncryptAndPemParse() {
        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = gen.generateKeyPair()
        val pem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(pair.public.encoded) +
            "\n-----END PUBLIC KEY-----"
        val parsed = Crypto.parseRsaPublicKey(pem)
        val aesKey = Crypto.newAesKey()
        val ct = Crypto.rsaEncrypt(
            parsed, Crypto.b64(aesKey).toByteArray(Charsets.UTF_8)
        )
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, pair.private)
        val recovered = String(cipher.doFinal(ct), Charsets.UTF_8)
        assertEquals(Crypto.b64(aesKey), recovered)
    }

    @Test
    fun pkcs1WrapProducesParseableSpki() {
        // Build a PKCS#1 RSAPublicKey from a generated SPKI by stripping
        // the SPKI header, then verify our wrapper restores an equal key.
        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = gen.generateKeyPair()
        val spki = pair.public.encoded
        // SPKI = SEQ { SEQ { OID, NULL } (15 bytes), BITSTRING { 0x00, PKCS1 } }
        // Find BIT STRING tag after the algorithm identifier.
        var i = 0
        // outer SEQUENCE header
        i += if ((spki[1].toInt() and 0x80) != 0) 2 + (spki[1].toInt() and 0x7F) else 2
        i += 15 // algorithm identifier
        check(spki[i] == 0x03.toByte()) { "expected BIT STRING" }
        i++
        val lenByte = spki[i].toInt() and 0xFF; i++
        if ((lenByte and 0x80) != 0) i += lenByte and 0x7F
        check(spki[i] == 0.toByte()) { "expected unused-bits byte" }
        i++
        val pkcs1 = spki.copyOfRange(i, spki.size)
        val pem = "-----BEGIN RSA PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs1) +
            "\n-----END RSA PUBLIC KEY-----"
        val parsed = Crypto.parseRsaPublicKey(pem)
        assertArrayEquals(spki, parsed.encoded)
    }
}
