package com.zizo.zyxel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZyxelClientTest {

    @Test
    fun extractPemFromJsonResponse() {
        // Router format: JSON wrapping the PEM. The PEM markers inside the
        // JSON string must not make the whole body look like a raw PEM.
        val pem = "-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----"
        val json = """{"RSAPublicKey":"-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----"}"""
        assertEquals(pem, ZyxelClient("192.168.1.1").extractPublicKeyPem(json))
    }

    @Test
    fun extractRawPemAndRejectGarbage() {
        val pem = "-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----"
        assertEquals(pem, ZyxelClient("192.168.1.1").extractPublicKeyPem(pem))
        assertNull(ZyxelClient("192.168.1.1").extractPublicKeyPem("{}"))
        assertNull(ZyxelClient("192.168.1.1").extractPublicKeyPem("not json"))
    }
}
