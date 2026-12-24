package com.yifeplayte.gboardwetype.hook.hooks.singlepackage.gboard

import com.yifeplayte.gboardwetype.engine.EngineBatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile

/**
 * Mutable state of the kernel's own pinyin composition.
 *
 * Fields keep the same threading/volatility contract previously held directly
 * by [WeTypeKernel]; pure display/slicing operations live here while Gboard
 * UI hooks and engine feeding stay in the kernel.
 */
internal class WeTypeShellState {
    enum class DropLastOutcome {
        SEPARATOR_REMOVED,
        SEGMENT_UNDONE,
        HINT_UNDONE,
        INPUT_TRIMMED,
        RESYNCED,
        MISMATCH,
    }

    val buffer = StringBuilder()
    val segments = ArrayList<ShellSegment>()
    val fed = StringBuilder()
    val generation = AtomicInteger()

    @Volatile
    var t9 = false

    @Volatile
    var batch: EngineBatch? = null

    @Volatile
    var pending = 0

    fun pendingDisplay(): String =
        WeTypeShellFormatter.pendingDisplay(buffer.toString(), batch?.pinyin, t9)

    fun committedText(): String =
        if (segments.isEmpty()) "" else segments.joinToString("") { it.word }

    /** Composing strip: chosen segments + pending pinyin (Gboard's decoded text). */
    fun display(): String {
        val pending = pendingDisplay()
        val committed = committedText()
        return when {
            committed.isEmpty() -> pending
            pending.isEmpty() -> committed
            // Gboard 原生已转换段与剩余拼音直接相连（如「测试yi xia」），
            // 中间不插入空格，否则中文与拼音之间会多出一段空白。
            else -> committed + pending
        }
    }

    fun replaceFed(newFed: String) {
        val raw = WeTypeShellFormatter.replaceFedLetters(buffer.toString(), newFed)
        buffer.setLength(0)
        buffer.append(raw)
        fed.setLength(0)
        fed.append(newFed)
    }

    fun remaining(cover: Int): String =
        WeTypeShellFormatter.remainingBuffer(buffer.toString(), cover, t9)

    fun covered(cover: Int): String =
        WeTypeShellFormatter.coveredBuffer(buffer.toString(), cover, t9)

    fun hasComposition(): Boolean =
        buffer.isNotEmpty() || pending > 0 || segments.isNotEmpty()

    /**
     * Mirrors the engine's `drop_last` result into the local composition state.
     * The engine reports which edit-stack operation it actually popped via
     * [input], so the adapter reconciles separators, converted segments, hint
     * edits, a single trailing key or a rewritten pending input accordingly.
     */
    fun applyDropLast(
        input: String,
        beforeFed: String,
        lastSegment: ShellSegment?,
        trailingSeparator: Boolean,
    ): DropLastOutcome {
        fun matches(expected: String): Boolean =
            if (t9) input.length == expected.length else input == expected
        return when {
            trailingSeparator -> {
                if (buffer.isNotEmpty()) {
                    val last = buffer.last()
                    val fedChar = if (t9) last in '2'..'9' else last in 'a'..'z'
                    if (!fedChar) buffer.setLength(buffer.length - 1)
                }
                DropLastOutcome.SEPARATOR_REMOVED
            }
            lastSegment != null && matches(lastSegment.fed + beforeFed) -> {
                segments.removeAt(segments.lastIndex)
                buffer.insert(0, lastSegment.raw)
                fed.insert(0, lastSegment.fed)
                DropLastOutcome.SEGMENT_UNDONE
            }
            matches(beforeFed) -> DropLastOutcome.HINT_UNDONE
            beforeFed.isNotEmpty() && matches(beforeFed.dropLast(1)) -> {
                var idx = buffer.length - 1
                while (idx >= 0) {
                    val c = buffer[idx]
                    val fedChar = if (t9) c in '2'..'9' else c in 'a'..'z'
                    if (fedChar) {
                        buffer.deleteCharAt(idx)
                        break
                    }
                    idx--
                }
                if (fed.isNotEmpty()) fed.setLength(fed.length - 1)
                DropLastOutcome.INPUT_TRIMMED
            }
            else -> {
                val synced = if (t9) {
                    WeTypeShellFormatter.t9DigitsOf(input)
                } else {
                    input.filter { it in 'a'..'z' }
                }
                if (synced.isNotEmpty()) {
                    if (t9) {
                        fed.setLength(0)
                        fed.append(synced)
                        buffer.setLength(0)
                        buffer.append(synced)
                    } else {
                        replaceFed(synced)
                    }
                    DropLastOutcome.RESYNCED
                } else {
                    DropLastOutcome.MISMATCH
                }
            }
        }
    }
}
