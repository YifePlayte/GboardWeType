package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import io.github.yifeplayte.weboard.engine.EngineBatch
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
    enum class CommitKind { FINISH_ONLY, PARTIAL, FULL }

    data class CommitPlan(
        val kind: CommitKind,
        val word: String,
        val index: Int,
        val text: String,
        val restFed: String = "",
        val display: String = "",
    )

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


    /** Clears all composition buffers and advances the generation guard. */
    fun clearComposition() {
        generation.incrementAndGet()
        buffer.setLength(0)
        fed.setLength(0)
        segments.clear()
        batch = null
    }

    /** Raw text committed by Enter while pinyin composition is pending. */
    fun rawCommitText(): String {
        val pendingRaw = if (t9) {
            pendingDisplay().filter { it in 'a'..'z' || it in 'A'..'Z' }
        } else {
            buffer.filter { it in 'a'..'z' || it in 'A'..'Z' || it == ';' }
        }
        return committedText() + pendingRaw
    }

    /**
     * Applies a candidate/segment commit to the local composition state and
     * returns what the kernel should do with the editor and engine. Selection
     * lookup and partial-segment conversion stay pure so the Gboard hook only
     * handles InputConnection/UI side effects.
     */
    fun planCommit(
        wordOverride: String? = null,
        indexOverride: Int? = null,
        selectIndices: Map<String, Int> = emptyMap(),
        selectCovers: Map<String, Int> = emptyMap(),
    ): CommitPlan? {
        val fedLen = fed.length
        val word: String
        val index: Int
        val cover: Int
        if (wordOverride != null) {
            word = wordOverride
            index = indexOverride ?: selectIndices[word] ?: 0
            cover = selectCovers[word] ?: fedLen
        } else {
            val current = batch
            if (fedLen == 0 || current == null) {
                val text = committedText()
                if (text.isEmpty()) return null
                generation.incrementAndGet()
                segments.clear()
                buffer.setLength(0)
                fed.setLength(0)
                batch = null
                return CommitPlan(CommitKind.FINISH_ONLY, "", -1, text)
            }
            val pick = 0
            word = current.words.getOrNull(pick) ?: return null
            index = current.indices.getOrNull(pick) ?: pick
            cover = current.covers.getOrNull(pick) ?: fedLen
        }
        generation.incrementAndGet()
        if (cover in 1 until fedLen) {
            segments.add(ShellSegment(word, covered(cover), fed.substring(0, cover)))
            val restFed = fed.substring(cover)
            val rest = remaining(cover)
            buffer.setLength(0)
            buffer.append(rest)
            fed.setLength(0)
            fed.append(restFed)
            batch = null
            return CommitPlan(
                kind = CommitKind.PARTIAL,
                word = word,
                index = index,
                text = "",
                restFed = restFed,
                display = display(),
            )
        }
        val text = committedText() + word
        segments.clear()
        buffer.setLength(0)
        fed.setLength(0)
        batch = null
        return CommitPlan(CommitKind.FULL, word, index, text)
    }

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
                    val fedChar = if (t9) last in '2'..'9' else WeTypeShellFormatter.isKeyChar(last)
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
                    val fedChar = if (t9) c in '2'..'9' else WeTypeShellFormatter.isKeyChar(c)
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
                    input.filter(WeTypeShellFormatter::isKeyChar)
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
