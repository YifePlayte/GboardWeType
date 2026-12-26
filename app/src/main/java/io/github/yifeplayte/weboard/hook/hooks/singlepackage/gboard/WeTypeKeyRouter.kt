package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.view.KeyEvent

/** Gboard special action codes relevant to shell key routing. */
internal data class WeTypeKeyActions(
    val readingTextSelect: Int?,
    val plainText: Int?,
    val alphabet: Int?,
)

/** Pure routing result; [WeTypeKernel] executes editor/engine side effects. */
internal sealed interface WeTypeKeyCommand {
    data class CommitThenInsert(
        val text: String,
        val mapPunctuation: Boolean = false,
    ) : WeTypeKeyCommand

    data class UppercaseLiteral(val text: String) : WeTypeKeyCommand
    data class AppendKey(val softKey: SoftKey) : WeTypeKeyCommand
    data object CommitComposition : WeTypeKeyCommand
    data object Space : WeTypeKeyCommand
    data object BackspaceComposition : WeTypeKeyCommand
    data object DeleteNoComposition : WeTypeKeyCommand
    data object CommitRaw : WeTypeKeyCommand
    data class ReadingCandidate(val candidate: Any) : WeTypeKeyCommand
    data object AppendSeparator : WeTypeKeyCommand
}

/**
 * Maps a Gboard [SoftKey] plus shell state to a composition command without
 * touching InputConnection, engine or reflection. Keeps Gboard keycode/action
 * matching out of the kernel execution body and makes key routing unit-testable.
 */
internal object WeTypeKeyRouter {
    fun route(
        softKey: SoftKey,
        actions: WeTypeKeyActions,
        hasComposition: Boolean,
    ): WeTypeKeyCommand? {
        val code = softKey.code
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 &&
            (softKey.intention != "DECODE" || softKey.physical)
        ) {
            val text = softKey.data as? String ?: return null
            if (text.isEmpty() || !hasComposition) return null
            return WeTypeKeyCommand.CommitThenInsert(text)
        }
        if (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z &&
            softKey.text?.firstOrNull()?.let { it in 'A'..'Z' } == true
        ) {
            val text = softKey.text ?: return null
            return WeTypeKeyCommand.UppercaseLiteral(text)
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
            code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
        ) {
            return WeTypeKeyCommand.AppendKey(softKey)
        }
        if (code == KeyEvent.KEYCODE_SPACE) {
            return if (hasComposition) WeTypeKeyCommand.CommitComposition else WeTypeKeyCommand.Space
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            return if (hasComposition) {
                WeTypeKeyCommand.BackspaceComposition
            } else {
                WeTypeKeyCommand.DeleteNoComposition
            }
        }
        if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return if (hasComposition) WeTypeKeyCommand.CommitRaw else null
        }
        if (code == actions.readingTextSelect) {
            val candidate = softKey.data ?: return null
            return WeTypeKeyCommand.ReadingCandidate(candidate)
        }
        if (code == actions.plainText || code == actions.alphabet) {
            val text = softKey.data as? String ?: return null
            if (text.isEmpty() || !hasComposition) return null
            return WeTypeKeyCommand.CommitThenInsert(text, mapPunctuation = true)
        }
        if (code == KeyEvent.KEYCODE_APOSTROPHE && hasComposition) {
            return WeTypeKeyCommand.AppendSeparator
        }
        if (code == KeyEvent.KEYCODE_SEMICOLON && hasComposition) {
            return WeTypeKeyCommand.AppendKey(softKey)
        }
        return null
    }
}
