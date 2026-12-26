package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoublePinConfigTest {
    @Test
    fun normalizesSolutionsAndIdentifiesSemicolonSchemes() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7), DoublePinConfig.SOLUTIONS)
        assertEquals(0, DoublePinConfig.normalize(-1))
        assertEquals(0, DoublePinConfig.normalize(8))
        assertEquals(3, DoublePinConfig.normalize(3))
        assertTrue(DoublePinConfig.usesSemicolon(1))
        assertTrue(DoublePinConfig.usesSemicolon(2))
        assertTrue(DoublePinConfig.usesSemicolon(6))
        assertFalse(DoublePinConfig.usesSemicolon(0))
        assertFalse(DoublePinConfig.usesSemicolon(3))
        assertFalse(DoublePinConfig.usesSemicolon(4))
        assertFalse(DoublePinConfig.usesSemicolon(5))
        assertFalse(DoublePinConfig.usesSemicolon(7))
    }
}
