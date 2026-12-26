package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeTypeKeyRouterTest {
    private val actions = WeTypeKeyActions(
        readingTextSelect = -10003,
        plainText = -10001,
        alphabet = -10002,
    )

    private fun key(
        code: Int,
        text: String? = null,
        data: Any? = text,
        intention: String? = null,
        physical: Boolean = false,
    ) = SoftKey(code, text, data, intention, physical)

    @Test
    fun routesDigitAndLetterInput() {
        val digit = key(KeyEvent.KEYCODE_2, "abc", intention = "DECODE")
        assertTrue(WeTypeKeyRouter.route(digit, actions, hasComposition = false) is WeTypeKeyCommand.AppendKey)
        assertTrue(WeTypeKeyRouter.route(digit, actions, hasComposition = true) is WeTypeKeyCommand.AppendKey)

        val literalDigit = key(KeyEvent.KEYCODE_2, "2")
        assertNull(WeTypeKeyRouter.route(literalDigit, actions, hasComposition = false))
        assertEquals(
            WeTypeKeyCommand.CommitThenInsert("2"),
            WeTypeKeyRouter.route(literalDigit, actions, hasComposition = true),
        )

        val letter = key(KeyEvent.KEYCODE_A, "a")
        assertTrue(WeTypeKeyRouter.route(letter, actions, hasComposition = true) is WeTypeKeyCommand.AppendKey)

        val upper = key(KeyEvent.KEYCODE_A, "A")
        assertEquals(
            WeTypeKeyCommand.UppercaseLiteral("A"),
            WeTypeKeyRouter.route(upper, actions, hasComposition = true),
        )
    }

    @Test
    fun routesCompositionControlKeys() {
        assertEquals(
            WeTypeKeyCommand.CommitComposition,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_SPACE), actions, hasComposition = true),
        )
        assertEquals(
            WeTypeKeyCommand.Space,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_SPACE), actions, hasComposition = false),
        )
        assertEquals(
            WeTypeKeyCommand.BackspaceComposition,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_DEL), actions, hasComposition = true),
        )
        assertEquals(
            WeTypeKeyCommand.DeleteNoComposition,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_DEL), actions, hasComposition = false),
        )
        assertEquals(
            WeTypeKeyCommand.CommitRaw,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_ENTER), actions, hasComposition = true),
        )
        assertNull(WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_ENTER), actions, hasComposition = false))
        assertEquals(
            WeTypeKeyCommand.AppendSeparator,
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_APOSTROPHE), actions, hasComposition = true),
        )
        assertNull(WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_APOSTROPHE), actions, hasComposition = false))
        assertTrue(
            WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_SEMICOLON, ";"), actions, hasComposition = true)
                is WeTypeKeyCommand.AppendKey
        )
        assertNull(WeTypeKeyRouter.route(key(KeyEvent.KEYCODE_SEMICOLON, ";"), actions, hasComposition = false))
    }

    @Test
    fun routesReadingAndPunctuationActions() {
        val candidate = Any()
        assertEquals(
            WeTypeKeyCommand.ReadingCandidate(candidate),
            WeTypeKeyRouter.route(
                key(actions.readingTextSelect!!, data = candidate),
                actions,
                hasComposition = true,
            ),
        )
        assertNull(
            WeTypeKeyRouter.route(
                key(actions.readingTextSelect!!, data = null),
                actions,
                hasComposition = true,
            )
        )
        assertEquals(
            WeTypeKeyCommand.CommitThenInsert("，", mapPunctuation = true),
            WeTypeKeyRouter.route(
                key(actions.plainText!!, data = "，"),
                actions,
                hasComposition = true,
            ),
        )
        assertNull(
            WeTypeKeyRouter.route(
                key(actions.alphabet!!, data = "a"),
                actions,
                hasComposition = false,
            )
        )
    }
}
