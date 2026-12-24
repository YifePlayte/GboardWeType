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

    @Test
    fun reconcilesDropLastOperations() {
        val shell = WeTypeShellState()
        shell.buffer.append("ni'")
        shell.fed.append("ni")
        assertEquals(
            WeTypeShellState.DropLastOutcome.SEPARATOR_REMOVED,
            shell.applyDropLast("ni", "ni", null, trailingSeparator = true),
        )
        assertEquals("ni", shell.buffer.toString())
        assertEquals("ni", shell.fed.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.segments.add(ShellSegment("你", "ni", "ni"))
        shell.buffer.append("hao")
        shell.fed.append("hao")
        assertEquals(
            WeTypeShellState.DropLastOutcome.SEGMENT_UNDONE,
            shell.applyDropLast("nihao", "hao", shell.segments.last(), trailingSeparator = false),
        )
        assertTrue(shell.segments.isEmpty())
        assertEquals("nihao", shell.buffer.toString())
        assertEquals("nihao", shell.fed.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.buffer.append("ni")
        shell.fed.append("ni")
        assertEquals(
            WeTypeShellState.DropLastOutcome.HINT_UNDONE,
            shell.applyDropLast("ni", "ni", null, trailingSeparator = false),
        )
        assertEquals("ni", shell.buffer.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.buffer.append("ni'ha")
        shell.fed.append("niha")
        assertEquals(
            WeTypeShellState.DropLastOutcome.INPUT_TRIMMED,
            shell.applyDropLast("nih", "niha", null, trailingSeparator = false),
        )
        assertEquals("ni'h", shell.buffer.toString())
        assertEquals("nih", shell.fed.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.buffer.append("ce'shi")
        shell.fed.append("ceshi")
        assertEquals(
            WeTypeShellState.DropLastOutcome.RESYNCED,
            shell.applyDropLast("cesui", "ceshi", null, trailingSeparator = false),
        )
        assertEquals("ce'sui", shell.buffer.toString())
        assertEquals("cesui", shell.fed.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.t9 = true
        shell.buffer.append("23")
        shell.fed.append("23")
        assertEquals(
            WeTypeShellState.DropLastOutcome.RESYNCED,
            shell.applyDropLast("hao", "23", null, trailingSeparator = false),
        )
        assertEquals("426", shell.buffer.toString())
        assertEquals("426", shell.fed.toString())

        shell.t9 = false
        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.buffer.append("ni")
        shell.fed.append("ni")
        assertEquals(
            WeTypeShellState.DropLastOutcome.MISMATCH,
            shell.applyDropLast("123", "ni", null, trailingSeparator = false),
        )
        assertEquals("ni", shell.buffer.toString())
        assertEquals("ni", shell.fed.toString())
    }
}
