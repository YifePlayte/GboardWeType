package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.content.ClipboardManager
import android.inputmethodservice.InputMethodService
import android.view.inputmethod.InputConnection
import io.github.yifeplayte.weboard.engine.EngineInputContext
import io.github.yifeplayte.weboard.hook.utils.Log

/**
 * Narrow host port over Gboard's InputMethodService/InputConnection surface.
 *
 * Keeps editor side effects (commit/composing/context capture/clipboard) out of
 * [WeTypeKernel]'s composition state logic so the controller can later depend
 * on this boundary instead of Android/Gboard classes directly.
 */
internal class WeTypeEditorHost(
    private val serviceProvider: () -> InputMethodService?,
) {
    private fun connection(): InputConnection? = serviceProvider()?.currentInputConnection

    fun hasConnection(): Boolean = connection() != null

    fun commitText(text: CharSequence) {
        connection()?.commitText(text, 1)
    }

    /** Commits text used by key commands where editor failures are non-fatal. */
    fun commitTextCatching(text: CharSequence) {
        runCatching { connection()?.commitText(text, 1) }
    }

    fun commitWithComposition(text: CharSequence, withComposition: Boolean) {
        val connection = connection() ?: return
        if (withComposition) {
            connection.setComposingText(text, 1)
            connection.finishComposingText()
        } else {
            connection.commitText(text, 1)
        }
    }

    fun clearComposing() {
        val connection = connection() ?: return
        runCatching {
            connection.setComposingText("", 1)
            connection.finishComposingText()
        }.onFailure { Log.w("WeType clear editor composing failed", it) }
    }

    fun captureContext(reason: Int): EngineInputContext? =
        WeTypeInputAdapter.captureInputContext(connection(), reason, ::clipboardText)

    /** Returns false when no editor connection is available. */
    fun commitDoubleSpacePeriod(): Boolean {
        val connection = connection() ?: return false
        val before = runCatching {
            connection.getTextBeforeCursor(1, 0)?.toString()
        }.getOrNull()
        runCatching {
            if (before == " ") {
                connection.deleteSurroundingText(1, 0)
                connection.commitText("。", 1)
                Log.i("WeType double space period")
            } else {
                connection.commitText(" ", 1)
            }
        }.onFailure { Log.w("WeType double space period failed", it) }
        return true
    }

    private fun clipboardText(): String {
        val manager = serviceProvider()?.getSystemService(ClipboardManager::class.java)
            ?: return ""
        return runCatching {
            manager.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }.getOrDefault("").take(WeTypeInputAdapter.MAX_CONTEXT_CHARS)
    }
}
