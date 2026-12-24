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
}
