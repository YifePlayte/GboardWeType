package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import io.github.yifeplayte.weboard.engine.EngineInputContext
import io.github.yifeplayte.weboard.engine.EngineSessionProfile
import io.github.yifeplayte.weboard.hook.utils.GboardRefs
import io.github.yifeplayte.weboard.hook.utils.Log

internal data class SoftKey(
    val code: Int,
    val text: String?,
    val data: Any?,
    val intention: String? = null,
    /** True when the event carries a physical KeyEvent (hardware keyboard). */
    val physical: Boolean = false,
    /** Key action enum name (PRESS / SLIDE_LEFT / UP...). */
    val action: String? = null,
)

/** Gboard key-event/input-context adaptation helpers used by [WeTypeKernel]. */
internal object WeTypeInputAdapter {
    const val MAX_CONTEXT_CHARS = 2000

    fun eventItems(refs: GboardRefs, event: Any): Array<*>? {
        val arr = runCatching { refs.fieldKeyItems.get(event) as? Array<*> }.getOrNull()
        return arr?.takeIf { it.isNotEmpty() }
    }

    /**
     * Event code: `adao.a()` returns the first key item code; resolved by
     * signature `()I` on the key event class (GboardRefs.methodKeyEventCode).
     */
    fun eventCodeOf(refs: GboardRefs, event: Any?): Int? {
        if (event == null) return null
        return runCatching { refs.methodKeyEventCode.invoke(event) as? Int }.getOrNull()
    }

    fun readSoftKey(refs: GboardRefs, event: Any): SoftKey? {
        // Gboard's pinyin decoder ignores key action DOWN/UP
        // (AbstractHmmPinyinDecodeProcessor.o checks adao.a against agkm.h/i);
        // physical DOWN is still action PRESS and is handled below via its
        // KeyEvent action.
        val action = runCatching { refs.fieldKeyAction.get(event)?.toString() }.getOrNull()
        if (action == "DOWN" || action == "UP") return null
        val keyEvent = runCatching {
            refs.fieldKeyKeyEvent?.get(event) as? android.view.KeyEvent
        }.getOrNull()
        val physical = keyEvent != null
        val array = eventItems(refs, event)
        if (array != null) {
            val readingSelect = refs.actions["READING_TEXT_SELECT"]
            val plainText = refs.actions["PLAIN_TEXT"]
            val alphabet = refs.actions["ALPHABET"]
            for (item in array) {
                if (item == null) continue
                val code = runCatching {
                    refs.fieldKeyItemCode.getInt(item)
                }.getOrNull() ?: continue
                val data = runCatching { refs.fieldKeyItemData.get(item) }.getOrNull()
                // Positive codes are Android keycodes. Negative codes are
                // Gboard special actions resolved from its keycode table; the
                // decoder consumes only text keys (PLAIN_TEXT/ALPHABET) and
                // READING_TEXT_SELECT. Other negative codes are internal
                // notices (e.g. SHOW_KEYBOARD_VIEW carrying an agpa enum).
                if (code < 0 &&
                    code != readingSelect &&
                    code != plainText &&
                    code != alphabet
                ) continue
                val intention = runCatching {
                    refs.fieldKeyItemIntention.get(item)?.toString()
                }.getOrNull()
                return SoftKey(code, data as? String, data, intention, physical, action)
            }
        }
        if (keyEvent == null || keyEvent.action != android.view.KeyEvent.ACTION_DOWN) {
            return null
        }
        val chars = keyEvent.unicodeChar.takeIf { it > 0 }
            ?.let { String(Character.toChars(it)) }
        return SoftKey(keyEvent.keyCode, chars, chars, physical = true, action = action)
    }

    fun buildSessionProfile(editorInfo: EditorInfo): EngineSessionProfile {
        val inputType = editorInfo.inputType and 0xfff
        val appScene = if (inputType == 33 || inputType == 209) 2 else 0
        val action = editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = editorInfo.imeOptions and
            EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        val returnKeyType = if (noEnterAction) {
            0
        } else when (action) {
            EditorInfo.IME_ACTION_GO -> 1
            EditorInfo.IME_ACTION_SEARCH -> 6
            EditorInfo.IME_ACTION_SEND -> 7
            EditorInfo.IME_ACTION_NEXT -> 4
            EditorInfo.IME_ACTION_DONE -> 9
            EditorInfo.IME_ACTION_PREVIOUS -> -1
            else -> 0
        }
        return EngineSessionProfile(
            appName = editorInfo.packageName.orEmpty(),
            appScene = appScene,
            returnKeyType = returnKeyType,
            textPlaceholder = editorInfo.hintText?.toString().orEmpty(),
            inputType = editorInfo.inputType,
        )
    }

    /**
     * Reads the committed text around the cursor like Gboard's
     * `AbstractHmmChineseDecodeProcessor.N` (editable text split at selection)
     * and WeType's `WxHldService.E1` (ExtractedText + selection).
     */
    fun captureInputContext(
        connection: InputConnection?,
        reason: Int,
        clipboardProvider: () -> String,
    ): EngineInputContext? {
        if (connection == null) return null
        val extracted = runCatching {
            connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        }.getOrNull()
        val text: CharSequence
        var start: Int
        var end: Int
        if (extracted != null) {
            text = extracted.text ?: ""
            start = extracted.selectionStart
            end = extracted.selectionEnd
        } else {
            val before = runCatching {
                connection.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0)
            }.getOrNull()?.toString().orEmpty()
            val selected = runCatching { connection.getSelectedText(0) }
                .getOrNull()?.toString().orEmpty()
            val after = runCatching {
                connection.getTextAfterCursor(MAX_CONTEXT_CHARS, 0)
            }.getOrNull()?.toString().orEmpty()
            return EngineInputContext(
                before = before.takeLast(MAX_CONTEXT_CHARS),
                on = selected.take(MAX_CONTEXT_CHARS),
                after = after.take(MAX_CONTEXT_CHARS),
                clipboard = if (reason == 8) clipboardProvider() else "",
                reason = reason,
            )
        }
        if (start > end) { val t = start; start = end; end = t }
        start = start.coerceIn(0, text.length)
        end = end.coerceIn(start, text.length)
        val before = text.substring(0, start).takeLast(MAX_CONTEXT_CHARS)
        val on = text.substring(start, end).take(MAX_CONTEXT_CHARS)
        val after = text.substring(end).take(MAX_CONTEXT_CHARS)
        val clipboard = if (reason == 8) clipboardProvider() else ""
        Log.i(
            "WeType input context reason=$reason before=${before.length} on=${on.length} " +
                "after=${after.length}"
        )
        return EngineInputContext(before, on, after, clipboard, reason)
    }
}
