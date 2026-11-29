package io.github.thatsfguy.meshcore.crypto

import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class Sha256Test {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `the FIPS 180-4 vectors`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hex(Sha256.hash(ByteArray(0))),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hex(Sha256.hash("abc".encodeToByteArray())),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hex(Sha256.hash("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
        )
    }

    @Test
    fun `agrees with the JVM digest at every padding boundary`() {
        // 55, 56 and 64 bytes are where the length field spills into a second block.
        val rnd = Random(1)
        for (len in 0..200) {
            val data = rnd.nextBytes(len)
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(data), Sha256.hash(data), "length $len")
        }
    }
}
