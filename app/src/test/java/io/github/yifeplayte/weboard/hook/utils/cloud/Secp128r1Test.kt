package io.github.yifeplayte.weboard.hook.utils.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Secp128r1Test {
    @Test
    fun generatedKeyPairsAgreeOnSharedSecret() {
        val alice = Secp128r1.generateKeyPair()
        val bob = Secp128r1.generateKeyPair()
        assertNotEquals(alice.publicKeyHex, bob.publicKeyHex)
        assertEquals(66, alice.publicKeyHex.length)
        assertTrue(alice.privatePem.startsWith("-----BEGIN PRIVATE KEY-----"))

        val aliceSecret = Secp128r1.deriveSharedKey(alice.privatePem, bob.publicKeyHex)
        val bobSecret = Secp128r1.deriveSharedKey(bob.privatePem, alice.publicKeyHex)
        assertArrayEquals(aliceSecret, bobSecret)
        assertEquals(32, aliceSecret.size)
        assertEquals(alice.publicKeyHex, Secp128r1.publicKeyHex(alice.privatePem))
    }
}
