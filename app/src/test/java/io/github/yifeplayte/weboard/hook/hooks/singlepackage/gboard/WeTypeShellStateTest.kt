package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import io.github.yifeplayte.weboard.engine.EngineBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun handlesSemicolonFinalInPartialCommitAndDropLast() {
        val shell = WeTypeShellState()
        shell.buffer.append("x;hk")
        shell.fed.append("x;hk")
        shell.batch = EngineBatch(1, listOf(4), listOf("行"), pinyin = "x ;hk", covers = listOf(2))
        val partial = shell.planCommit()!!
        assertEquals(WeTypeShellState.CommitKind.PARTIAL, partial.kind)
        assertEquals("行", partial.word)
        assertEquals("hk", partial.restFed)
        assertEquals("行hk", partial.display)
        assertEquals(ShellSegment("行", "x;", "x;"), shell.segments.single())
        assertEquals("hk", shell.buffer.toString())

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.segments.clear()
        shell.buffer.append("x;")
        shell.fed.append("x;")
        assertEquals(
            WeTypeShellState.DropLastOutcome.INPUT_TRIMMED,
            shell.applyDropLast("x", "x;", null, trailingSeparator = false),
        )
        assertEquals("x", shell.buffer.toString())
        assertEquals("x", shell.fed.toString())
        assertEquals(
            WeTypeShellState.DropLastOutcome.INPUT_TRIMMED,
            shell.applyDropLast("", "x", null, trailingSeparator = false),
        )
        assertEquals("", shell.buffer.toString())
    }

    @Test
    fun plansCommitModesAndUpdatesState() {
        val shell = WeTypeShellState()
        assertNull(
            shell.planCommit(
                selectIndices = emptyMap(),
                selectCovers = emptyMap(),
            )
        )

        shell.segments.add(ShellSegment("测试", "ce'shi", "ceshi"))
        val finish = shell.planCommit()
        assertEquals(WeTypeShellState.CommitKind.FINISH_ONLY, finish!!.kind)
        assertEquals("测试", finish.text)
        assertEquals(-1, finish.index)
        assertTrue(shell.segments.isEmpty())
        assertEquals("", shell.committedText())

        shell.buffer.append("nihao")
        shell.fed.append("nihao")
        shell.batch = EngineBatch(1, listOf(7), listOf("你好"), pinyin = "ni hao", covers = listOf(5))
        val full = shell.planCommit()
        assertEquals(WeTypeShellState.CommitKind.FULL, full!!.kind)
        assertEquals("你好", full.word)
        assertEquals(7, full.index)
        assertEquals("你好", full.text)
        assertEquals("", shell.buffer.toString())
        assertEquals("", shell.fed.toString())
        assertNull(shell.batch)

        shell.buffer.append("nihao")
        shell.fed.append("nihao")
        shell.batch = EngineBatch(1, listOf(3), listOf("你"), pinyin = "ni hao", covers = listOf(2))
        val partial = shell.planCommit()
        assertEquals(WeTypeShellState.CommitKind.PARTIAL, partial!!.kind)
        assertEquals("你", partial.word)
        assertEquals(3, partial.index)
        assertEquals("hao", partial.restFed)
        assertEquals("你hao", partial.display)
        assertEquals(1, shell.segments.size)
        assertEquals(ShellSegment("你", "ni", "ni"), shell.segments.single())
        assertEquals("hao", shell.buffer.toString())
        assertEquals("hao", shell.fed.toString())
        assertNull(shell.batch)

        shell.buffer.setLength(0)
        shell.fed.setLength(0)
        shell.buffer.append("nihao")
        shell.fed.append("nihao")
        val override = shell.planCommit(
            wordOverride = "拟好",
            indexOverride = 9,
            selectIndices = emptyMap(),
            selectCovers = mapOf("拟好" to 2),
        )
        assertEquals(WeTypeShellState.CommitKind.PARTIAL, override!!.kind)
        assertEquals(9, override.index)
        assertEquals("你拟好hao", shell.display())
    }

    @Test
    fun buildsRawCommitTextAndClearsComposition() {
        val shell = WeTypeShellState()
        shell.segments.add(ShellSegment("测试", "ce'shi", "ceshi"))
        shell.buffer.append("ni'hao")
        shell.fed.append("nihao")
        shell.t9 = false
        assertEquals("测试nihao", shell.rawCommitText())
        val gen = shell.generation.get()
        shell.clearComposition()
        assertEquals(gen + 1, shell.generation.get())
        assertFalse(shell.hasComposition())
        assertEquals("", shell.rawCommitText())

        shell.t9 = true
        shell.buffer.append("64")
        shell.fed.append("64")
        shell.batch = EngineBatch(1, listOf(0), listOf("你"), pinyin = "ni")
        assertEquals("ni", shell.rawCommitText())
    }
}
