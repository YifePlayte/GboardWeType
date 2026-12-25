package io.github.yifeplayte.weboard.hook.utils.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SnappyTest {
    @Test
    fun decodesLiteralBlock() {
        val input = byteArrayOf(
            0x05,
            0x10, // literal, length 5
            'h'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(),
            'l'.code.toByte(), 'o'.code.toByte(),
        )
        assertEquals("hello", String(Snappy.uncompress(input), Charsets.UTF_8))
    }

    @Test
    fun decodesCopyBlock() {
        val input = byteArrayOf(
            0x06,
            0x04, // literal, length 2
            'a'.code.toByte(), 'b'.code.toByte(),
            0x01, // copy-1, length 4
            0x02, // offset 2
        )
        assertEquals("ababab", String(Snappy.uncompress(input), Charsets.UTF_8))
    }

    @Test
    fun rejectsTruncatedBlock() {
        assertThrows(IllegalArgumentException::class.java) {
            Snappy.uncompress(byteArrayOf(0x05, 0x10, 'h'.code.toByte()))
        }
    }
}
