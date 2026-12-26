package io.github.yifeplayte.weboard.engine

/**
 * Candidate event produced by a pinyin engine.
 *
 * This is the adapter-facing contract (independent of the WeType harness):
 * the words in display order, the pinyin/syllable hints the keyboard shows,
 * the engine input string the event belongs to, and the input letters each
 * candidate covers (for Gboard's converted-segment model).
 */
data class EngineBatch(
    val generation: Long,
    val indices: List<Int>,
    val words: List<String>,
    /** Predicted pinyin syllables of the top candidate ("ni hao"). */
    val pinyin: String = "",
    /** Alternative syllables for the current input unit (9-key side column). */
    val syllables: List<String> = emptyList(),
    /** Input string the engine attached to this candidate event. */
    val input: String = "",
    /** Input letters each word covers; a short word leaves the rest pending. */
    val covers: List<Int> = emptyList(),
) {
    val isEmpty get() = words.isEmpty()
}

/** Reply to selecting a candidate (official select_candidate semantics). */
sealed interface EngineSelectResult {
    /** The candidate covered every fed letter; the session input is empty. */
    data object All : EngineSelectResult

    /** Only a prefix was taken; [batch] holds candidates for the rest. */
    data class Partial(val batch: EngineBatch) : EngineSelectResult
}

/**
 * Text around the cursor passed to the engine (`WxhldApi.set_text_around_cursor`
 * / WeType `TextAroundCursor`). Reasons follow `TextAroundCursorChangeReason`
 * (Default=0, SwitchInputBox=6, ClipboardChange=8).
 */
data class EngineInputContext(
    val before: String = "",
    val on: String = "",
    val after: String = "",
    val clipboard: String = "",
    val reason: Int = 0,
)

/**
 * Application/field context read from EditorInfo and pushed into the engine's
 * SessionConfig (`app_name` / `app_scene` / `return_key_type` /
 * `text_place_holder`). WeType's client fills these in `i0.N2`
 * (`app_name = current package`, `app_scene = 2` for email input types
 * 33/209, `return_key_type` mapped from the editor action via `i0.J2`,
 * `text_place_holder` from the editor's hint text).
 */
data class EngineSessionProfile(
    val appName: String = "",
    val appScene: Int = 0,
    val returnKeyType: Int = 0,
    val textPlaceholder: String = "",
    /** EditorInfo.inputType (low nibble = TYPE_CLASS_*), mirrors WeType N.a.E1. */
    val inputType: Int = 0,
)

/**
 * Decoder surface Gboard's Chinese IME needs from a pinyin engine.
 *
 * Gboard's own HMM session contract (`defpackage.otw` in 18.8.4) is:
 * input / delete / select / candidate event / composing text (pinyin +
 * syllable units) / next-word association / runtime config / text around
 * cursor. The Gboard adapter (`WeTypeKernel`) only talks to this interface;
 * WeChat's harness (`EngineDaemon`) implements it. A different decoder can be
 * plugged in by providing another implementation.
 */
interface PinyinEngine {
    val isReady: Boolean

    /** Native candidate-event push sink (installed by the adapter). */
    var candidateEventSink: ((input: String, known: Boolean) -> Unit)?

    /** Native push for a late cloud association result (installed by the adapter). */
    var cloudEventSink: (() -> Unit)?

    fun ensureStarted()

    /** Drops the pending input and starts a fresh session. */
    fun reset()

    /** Feeds 26-key letters; the returned event is the candidate batch. */
    fun input(keys: String): EngineBatch?

    /** Feeds 9-key digits (the engine expands them to its key groups). */
    fun inputT9(keys: String): EngineBatch?

    /**
     * Feeds input without waiting for the candidate event. Candidate updates
     * arrive asynchronously through the candidate event sink; callers use
     * [awaitCandidates] when they need a barrier before commit/select.
     */
    fun inputAsync(keys: String, t9: Boolean = false): Boolean

    /**
     * Waits briefly for the queued candidate event matching [input] and
     * returns its batch. Used only as a commit/select barrier, never per key.
     */
    fun awaitCandidates(input: String, t9: Boolean = false): EngineBatch?

    /** Feeds the phrase/word separator key (`'`) into the engine session. */
    fun separator(): EngineBatch?

    /**
     * Deletes the last [n] pending-input units in the engine session and
     * returns the refreshed candidate event (official `drop_last`).
     */
    fun dropLast(n: Int): EngineBatch?

    /** Selects candidate [index] without waiting for a refreshed batch. */
    fun select(index: Int): Boolean

    /**
     * Selects a candidate. A candidate that only covers a prefix keeps the
     * remaining input pending and returns the refreshed candidate event.
     */
    fun selectDetailed(index: Int): EngineSelectResult?

    /**
     * Candidate event queued for [input] (late/cloud results, driven by the
     * native candidate event push). Null when no newer matching event exists.
     * [t9] matches the input by 9-key groups.
     */
    fun candidatesForInput(input: String, t9: Boolean = false): EngineBatch?

    /** Takes the latest queued candidate event of the active session (known or not). */
    fun latestQueuedEvent(input: String): EngineBatch?

    /** Applies a reading-column syllable and returns refreshed candidates. */
    fun hintSyllable(index: Int): EngineBatch?

    /** Next-word association after a commit. */
    fun association(): EngineBatch?

    /**
     * Pulls a late cloud input result (CloudEngineResult type=2) for [input]
     * and merges it with the current input candidates. Null when no matching
     * cloud result arrived.
     */
    fun cloudInput(input: String): EngineBatch?

    /**
     * Pulls a late cloud association result and returns the merged association
     * batch (local association followed by new cloud candidates). Null when no
     * new cloud result arrived.
     */
    fun cloudAssociation(): EngineBatch?

    /** Supplies text around the cursor (before/selection/after/clipboard). */
    fun setInputContext(context: EngineInputContext)

    /** Supplies EditorInfo-derived app/field context for new sessions. */
    fun setSessionProfile(profile: EngineSessionProfile)

    fun setCloudEnabled(enabled: Boolean)

    /** Updates the 拼写 Plus sub-switches; applied on the next session reset. */
    fun setPlusOptions(smart: Boolean, correct: Boolean, emoji: Boolean, kaomoji: Boolean) {}

    /** Updates the 辅助输入 options; applied on the next session reset. */
    fun setAuxOptions(fuzzyFlags: Int, englishAutocorrect: Boolean, association: Boolean) {}

    fun setKeyboardType(t9: Boolean)

    /** Updates the 26-key double-pinyin scheme (0 = full pinyin, 1..7 = schemes). */
    fun setDoublePinSolution(solution: Int) {}

    /**
     * Host UI state mirroring WeType's g2/分页 predicates:
     * custom phrase edit active (t.a.u), request-AI active (ai.h.a.x),
     * custom-emoji active (customemoji.b.a.y), alternative-words keyboard
     * (N.C1(t.r)), hardware keyboard connected (hardware.i.b), and large screen
     * (l1.V1: landscape or unfolded foldable/tablet).
     */
    fun setHostState(
        customPhrase: Boolean,
        requestAi: Boolean,
        customEmoji: Boolean,
        alternativeWordsKeyboard: Boolean,
        hardwareKeyboard: Boolean,
        largeScreen: Boolean,
    ) {}
}
