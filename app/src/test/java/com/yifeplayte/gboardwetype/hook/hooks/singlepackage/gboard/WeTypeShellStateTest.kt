package com.yifeplayte.gboardwetype.hook.hooks.singlepackage.gboard

import com.yifeplayte.gboardwetype.engine.EngineBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeTypeShellStateTest {
    @Test
    fun composesPendingAndCommittedDisplay() {
        val shell = WeTypeShellState()
        shell.buffer.append("xi'an")
        shell.batch = EngineBatch(1, listOf(0), listOf("西安"), pinyin = "xi an")
        assertEquals("xi'an", shell.display())
        assertTrue(shell.hasComposition())

        shell.segments.add(ShellSegment("测试", "ce'shi", "ceshi"))
        shell.buffer.setLength(0)
        shell.buffer.append("yi")
        shell.batch = null
        assertEquals("测试yi", shell.display())
        assertEquals("测试", shell.committedText())
    }

    @Test
    fun replacesFedAndSlicesBuffers() {
        val shell = WeTypeShellState()
        shell.buffer.append("ce'shi")
        shell.fed.append("ceshi")
        shell.replaceFed("cesui")
        assertEquals("ce'sui", shell.buffer.toString())
        assertEquals("cesui", shell.fed.toString())
        assertEquals("ce", shell.covered(2))
        assertEquals("sui", shell.remaining(2))
        shell.t9 = true
        shell.buffer.setLength(0)
        shell.buffer.append("23'456")
        assertEquals("23", shell.covered(2))
        assertEquals("456", shell.remaining(2))
        shell.pending = 1
        shell.buffer.setLength(0)
        shell.segments.clear()
        assertTrue(shell.hasComposition())
        shell.pending = 0
        assertFalse(shell.hasComposition())
    }
}
