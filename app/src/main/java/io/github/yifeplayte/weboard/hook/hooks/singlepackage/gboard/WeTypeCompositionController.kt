package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.github.yifeplayte.weboard.engine.EngineBatch
import io.github.yifeplayte.weboard.engine.DoublePinConfig
import io.github.yifeplayte.weboard.engine.EngineDaemon
import io.github.yifeplayte.weboard.engine.EngineInputContext
import io.github.yifeplayte.weboard.engine.EngineSessionProfile
import io.github.yifeplayte.weboard.engine.PinyinEngine
import io.github.yifeplayte.weboard.hook.utils.Log
import io.github.yifeplayte.weboard.hook.utils.XSharedPreferences
import java.util.concurrent.Executor
import kotlin.concurrent.Volatile

/**
 * Owns WeType composition state, engine feeding and candidate/association
 * orchestration, independent of Gboard hook installation/reflection.
 * Gboard-specific editor and candidate operations go through narrow host
 * ports; Gboard hook callbacks call into this controller.
 */
internal class WeTypeCompositionController(
    private val mainHandler: Handler,
    private val backgroundExecutor: Executor,
    private val editorHost: WeTypeEditorHost,
    private val candidateHost: WeTypeCandidateHost,
    private val imeServiceProvider: () -> InputMethodService?,
    private val engineProvider: () -> PinyinEngine?,
    private val weTypeEngineProvider: () -> EngineDaemon?,
) {
    companion object {
        private const val DOUBLE_SPACE_PERIOD_SWITCH = "enable_double_tap_space"
        private const val DOUBLE_SPACE_PERIOD_MILLIS = 400L
        private const val ASSOCIATION_SWITCH = WeTypeEngineConfig.ASSOCIATION_SWITCH
        private const val MIN_INPUT_LENGTH = 1
        private const val ENGINE_RETRY_MILLIS = 30_000L
    }

    data class CandidateSelection(
        val reading: String,
        val index: Int?,
        val inComposition: Boolean,
    )

    @Volatile
    private var lastSpaceTapAt = 0L

    @Volatile
    private var lastReading: String? = null

    @Volatile
    private var t9Mode = false

    /** Mirrors WeType hardware.i.b(): true after a physical hardware key event. */
    @Volatile
    private var hardwareKeyboardMode = false

    @Volatile
    private var engineReading: String = ""

    @Volatile
    private var engineBatch: EngineBatch? = null

    @Volatile
    private var selectIndices: Map<String, Int> = emptyMap()

    /** Input letters each candidate covers; a short pick keeps the rest composing. */
    @Volatile
    private var selectCovers: Map<String, Int> = emptyMap()

    @Volatile
    private var associationIndices: Map<String, Int> = emptyMap()

    /** True while the next-word association strip is visible. */
    @Volatile
    private var associationVisible = false

    /** Bumped on every association render/hide so stale cloud results are dropped. */
    @Volatile
    private var associationEpoch = 0

    /** More-candidates pagination state (generation/end/pending demand). */
    private val paging = WeTypeCandidatePaging()

    /** Own composition state: raw input buffer, layout mode and last engine batch. */
    private val shell = WeTypeShellState()

    private val engineLock = Object()

    /** True while committing a candidate we selected ourselves (skip substitution). */
    @Volatile
    private var committingOurSelection = false

    @Volatile
    private var engineRetryAt = 0L

    private val pipeline = WeTypeCompositionPipeline(
        mainExecutor = Executor { command -> mainHandler.post(command) },
        engineProvider = engineProvider,
        shellGeneration = { shell.generation.get() },
        onRemaining = { batch ->
            shell.batch = batch
            setShellComposing(shell.display())
            pushShellSyllables(batch)
            pushShellCandidates()
        },
        onAssociation = { batch -> showAssociation(batch) },
        onCommitted = { commit ->
            Log.i("WeType shell committed ${commit.word} (index=${commit.index})")
        },
        prepareCommit = { settleBeforeCommit() },
    )

    fun close() {
        pipeline.close()
    }

    fun applyEngineSwitches(daemon: PinyinEngine) {
        WeTypeEngineConfig.apply(daemon, imeServiceProvider(), hardwareKeyboardMode)
    }

    fun onConfigurationChanged() {
        hardwareKeyboardMode = false
        engineProvider()?.let { applyEngineSwitches(it) }
    }

    fun onReadingText(reading: String, t9: Boolean) {
        if (t9 != t9Mode) {
            t9Mode = t9
            Log.i("WeType T9 mode=$t9")
        }
        if (reading != lastReading) {
            lastReading = reading
            if (reading.isEmpty()) clearLocalState()
        }
    }

    /** Updates association state when Gboard replaces the candidate view externally. */
    fun onCandidateViewBefore(list: List<*>): Boolean {
        if (!candidateHost.isOwnList(list)) {
            if (associationVisible) {
                // Gboard cleared/replaced the candidate view on its own
                // (e.g. after committing); the association is no longer displayed.
                associationVisible = false
                associationIndices = emptyMap()
                associationEpoch++
            }
            return false
        }
        return true
    }

    fun onClearAll() {
        if (shell.hasComposition()) {
            Log.i("WeType clear all")
            clearShellComposition()
        }
    }

    fun buildCandidateEventArgs(): Array<Any?>? {
        val reading = lastReading
            ?.takeIf { it.length >= MIN_INPUT_LENGTH }
            ?: return null
        val batch = fetch(reading) ?: return null
        if (batch.isEmpty) return null
        val built = buildList(batch) ?: return null
        return arrayOf(built, built.first(), built.size > 6)
    }

    /** Returns the replacement text for Gboard's space commit, or null to keep it. */
    fun replaceSpaceCommitText(text: CharSequence): CharSequence? {
        val reading = lastReading ?: return null
        if (reading.isEmpty()) return null
        if (committingOurSelection) return null
        val batch = engineBatch ?: return null
        val first = batch.words.firstOrNull() ?: return null
        if (text.toString() == first) return null
        val index = selectIndices[first] ?: batch.indices.firstOrNull() ?: 0
        Log.i("WeType space commit replaced \"$text\" -> $first (index=$index)")
        backgroundExecutor.execute {
            if (isNewComposition(reading)) return@execute
            runCatching { engineProvider()?.select(index) }
            val association = runCatching { engineProvider()?.association() }.getOrNull()
            if (association != null && !association.isEmpty) {
                mainHandler.post {
                    if (!isNewComposition(reading)) showAssociation(association)
                }
            }
        }
        return first
    }

    fun planCandidateSelection(word: String, isAssociation: Boolean): CandidateSelection {
        val reading = lastReading.orEmpty()
        val index = if (isAssociation) {
            associationIndices[word]
        } else {
            selectIndices[word]
        }
        return CandidateSelection(
            reading = reading,
            index = index,
            inComposition = shell.buffer.isNotEmpty() || isAssociation,
        )
    }

    fun commitSelectedInComposition(word: String, index: Int?) {
        val withComposition = shell.buffer.isNotEmpty()
        if (withComposition && !batchMatchesFed(shell.batch, shell.fed.toString(), shell.t9)) {
            Log.w("WeType stale candidate tap ignored word=$word")
            return
        }
        pipeline.postAfterFeeds {
            commitShell(withComposition, word, index)
        }
    }

    fun beginExternalCommit() {
        committingOurSelection = true
    }

    fun endExternalCommit() {
        committingOurSelection = false
    }

    fun captureInputContext(reason: Int): EngineInputContext? =
        editorHost.captureContext(reason)

    fun completeExternalCommit(
        marker: String,
        word: String,
        reading: String,
        index: Int?,
        afterCommitContext: EngineInputContext?,
    ) {
        if (index != null) {
            backgroundExecutor.execute {
                // The composition is being cleared right after the commit;
                // only a *new* reading means the suggestion is already stale.
                if (isNewComposition(reading)) return@execute
                afterCommitContext?.let { engineProvider()?.setInputContext(it) }
                val ok = runCatching { engineProvider()?.select(index) }.getOrDefault(false)
                Log.i("WeType association select index=$index ok=$ok")
                val batch = runCatching { engineProvider()?.association() }.getOrNull()
                if (batch != null && !batch.isEmpty) {
                    Log.i("WeType association -> ${batch.words}")
                    mainHandler.post {
                        if (!isNewComposition(reading)) showAssociation(batch)
                    }
                }
            }
        }
        clearLocalState()
        Log.i("WeType committed $word ($marker, index=$index)")
    }

    fun onPageableVisibilityChanged() {
        mainHandler.post {
            // WeChat `l1()` only pulls one normal batch when the filtered list
            // has fewer than 25 entries.
            val loaded = shell.batch?.words?.size ?: 0
            if (loaded < WeTypeCandidatePaging.MORE_MIN_LOADED) {
                requestMoreShellCandidates(minTotal = loaded + 1)
            }
        }
    }

    fun onPageablePageChanged(oldPage: Int) {
        val page = candidateHost.pageableCurrentPage()
        // dl() also runs as a no-op re-apply after holder.k(List) and during
        // resets; only a real user page change should fetch.
        if (!paging.shouldPrefetchPage(page, oldPage)) return
        val pageSize = candidateHost.pageablePageSize()
        mainHandler.post {
            val gen = shell.generation.get()
            if (paging.claimPagePrefetch(
                    page = page,
                    loaded = candidateHost.pageableLoadedCount(),
                    pageSize = pageSize,
                    gen = gen,
                )
            ) {
                // One T1(true) batch (26/20/36) per page change keeps the current
                // page and one page ahead ready; never cascade in a tight loop.
                requestMoreShellCandidates(prefetch = true)
            }
        }
    }

    fun onInputSessionEnded(reason: String) {
        val work = {
            if (shell.hasComposition()) {
                Log.i("WeType leftover cleared on $reason")
                clearShellComposition()
            } else {
                clearLocalState()
                clearAssociations()
            }
            pipeline.submitFeed { engineProvider()?.reset() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            work()
        } else {
            mainHandler.post(work)
        }
    }

    fun onInputSessionStarted(editorInfo: android.view.inputmethod.EditorInfo?) {
        val work = {
            if (shell.hasComposition()) {
                Log.i("WeType leftover cleared on startInputView")
                clearShellComposition()
            }
            val profile = editorInfo?.let { WeTypeInputAdapter.buildSessionProfile(it) }
            val context = captureInputContext(6)
            pipeline.submitFeed {
                profile?.let { engineProvider()?.setSessionProfile(it) }
                engineProvider()?.reset()
                context?.let { engineProvider()?.setInputContext(it) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            work()
        } else {
            mainHandler.post(work)
        }
    }

    fun dispatchShellKey(softKey: SoftKey): Boolean {
        val actions = candidateHost.keyActions() ?: return false
        if (softKey.physical && !hardwareKeyboardMode) {
            hardwareKeyboardMode = true
            engineProvider()?.let { applyEngineSwitches(it) }
            Log.i("WeType hardware keyboard mode")
        }
        if (softKey.code != KeyEvent.KEYCODE_SPACE) lastSpaceTapAt = 0L
        val hasComposition = shell.hasComposition()
        val routeKey = if (hasComposition && !softKey.physical &&
            (softKey.code == KeyEvent.KEYCODE_APOSTROPHE ||
                softKey.code == KeyEvent.KEYCODE_SHIFT_LEFT ||
                softKey.code == KeyEvent.KEYCODE_SHIFT_RIGHT) &&
            DoublePinConfig.usesSemicolon(
                DoublePinConfig.normalize(XSharedPreferences.getInt(DoublePinConfig.KEY, 0))
            )
        ) {
            softKey.copy(code = KeyEvent.KEYCODE_SEMICOLON, text = ";", data = ";")
        } else {
            softKey
        }
        val command = WeTypeKeyRouter.route(
            routeKey,
            actions,
            hasComposition,
        ) ?: return false
        return when (command) {
            is WeTypeKeyCommand.CommitThenInsert -> {
                val text = if (command.mapPunctuation) {
                    candidateHost.convertPunctuation(command.text)
                } else {
                    command.text
                }
                pipeline.postAfterFeeds {
                    commitShell(true)
                    editorHost.commitTextCatching(text)
                }
                true
            }
            is WeTypeKeyCommand.UppercaseLiteral -> {
                val text = command.text
                pipeline.postAfterFeeds {
                    val committed = shell.hasComposition()
                    if (committed) commitShell(true)
                    editorHost.commitTextCatching(text)
                    if (associationVisible) clearAssociations()
                    clearLocalState()
                    val inputContext = captureInputContext(0)
                    if (committed) {
                        // commitShell() captured the context before the uppercase
                        // character; refresh it so association/select sees the A.
                        pipeline.updatePendingCommitContext(inputContext)
                    } else if (inputContext != null) {
                        pipeline.submitFeed { engineProvider()?.setInputContext(inputContext) }
                    }
                }
                true
            }
            is WeTypeKeyCommand.AppendKey -> {
                shell.pending++
                pipeline.postShellMain {
                    try {
                        appendShellKey(command.softKey)
                    } finally {
                        if (shell.pending > 0) shell.pending--
                    }
                }
                true
            }
            WeTypeKeyCommand.CommitComposition -> {
                lastSpaceTapAt = 0L
                pipeline.postAfterFeeds { commitShell(true) }
                true
            }
            WeTypeKeyCommand.Space -> handleDoubleSpacePeriod()
            WeTypeKeyCommand.BackspaceComposition -> {
                pipeline.postShellMain { backspaceShell() }
                true
            }
            WeTypeKeyCommand.DeleteNoComposition -> {
                // 无组合输入且联想条确实可见时，第一次删除只隐藏联想并恢复
                // Gboard 工具栏，不删除编辑器文本；若联想条不可见（状态遗留）
                // 则不拦截这次删除，直接交给 Gboard 删除文本。
                if (associationVisible) {
                    if (isAssociationVisible()) {
                        associationIndices = emptyMap()
                        associationVisible = false
                        mainHandler.post { clearAssociations() }
                        true
                    } else {
                        Log.i("WeType stale association cleared on delete")
                        associationIndices = emptyMap()
                        associationVisible = false
                        associationEpoch++
                        false
                    }
                } else {
                    false
                }
            }
            WeTypeKeyCommand.CommitRaw -> {
                pipeline.postAfterFeeds { commitShellRaw() }
                true
            }
            is WeTypeKeyCommand.ReadingCandidate -> handleReadingCandidate(command.candidate)
            WeTypeKeyCommand.AppendSeparator -> {
                pipeline.postShellMain { appendShellSeparator() }
                true
            }
        }
    }

    private fun appendShellSeparator() {
        val daemon = engineProvider() ?: return
        if (shell.buffer.isEmpty() && shell.segments.isEmpty()) return
        shell.buffer.append('\'')
        associationVisible = false
        val gen = shell.generation.incrementAndGet()
        setShellComposing(shell.display())
        pipeline.submitFeed {
            val batch = runCatching { daemon.separator() }.getOrNull()
            mainHandler.post {
                if (gen != shell.generation.get()) return@post
                if (batch != null) {
                    shell.batch = batch
                    setShellComposing(shell.display())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                } else {
                    Log.w("WeType separator failed")
                }
            }
        }
    }

    private fun appendShellKey(softKey: SoftKey) {
        val ch = when {
            softKey.code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                val digit = if (softKey.code == KeyEvent.KEYCODE_0) '0'
                    else ('1' + (softKey.code - KeyEvent.KEYCODE_1))
                if (digit !in '2'..'9') return
                if (shell.buffer.isEmpty()) {
                    shell.t9 = true
                } else if (!shell.t9) {
                    // Layout switched mid-composition; do not append T9 digits
                    // to a 26-key letter buffer.
                    return
                }
                digit
            }
            else -> {
                if (shell.buffer.isEmpty()) {
                    shell.t9 = false
                } else if (shell.t9) {
                    // Layout switched mid-composition; do not append letters
                    // to a T9 digit buffer.
                    return
                }
                val ch = if (softKey.code == KeyEvent.KEYCODE_SEMICOLON) {
                    ';'
                } else {
                    softKey.text?.lowercase()?.firstOrNull() ?: return
                }
                if (ch == ';') {
                    if (!DoublePinConfig.usesSemicolon(
                            DoublePinConfig.normalize(XSharedPreferences.getInt(DoublePinConfig.KEY, 0))
                        )
                    ) return
                } else if (ch !in 'a'..'z') {
                    return
                }
                ch
            }
        }
        appendShellChar(ch)
    }

    private fun backspaceShell() {
        val daemon = engineProvider() ?: return
        if (shell.buffer.isEmpty() && shell.segments.isEmpty()) return
        // Serialize behind pending engine feeds (e.g. a syllable hint whose
        // result updates shell state on the main thread): take the state
        // snapshot on the main thread after earlier feed tasks have posted
        // their updates, then run drop_last on the feed thread.
        pipeline.submitFeed {
            val latch = java.util.concurrent.CountDownLatch(1)
            var gen = 0
            var beforeFed = ""
            var lastSegment: ShellSegment? = null
            var trailingSeparator = false
            var empty = false
            mainHandler.post {
                if (shell.buffer.isEmpty() && shell.segments.isEmpty()) {
                    empty = true
                } else {
                    gen = shell.generation.incrementAndGet()
                    beforeFed = shell.fed.toString()
                    lastSegment = shell.segments.lastOrNull()
                    val last = shell.buffer.lastOrNull()
                    trailingSeparator = last != null &&
                        !(if (shell.t9) last in '2'..'9' else WeTypeShellFormatter.isKeyChar(last))
                }
                latch.countDown()
            }
            runCatching { latch.await() }
            if (empty) return@submitFeed
            val dropped = runCatching { daemon.dropLast(1) }.getOrNull()
            mainHandler.post {
                if (gen != shell.generation.get()) return@post
                if (dropped == null) {
                    Log.w("WeType backspace drop_last failed")
                    return@post
                }
                val input = dropped.input
                when (shell.applyDropLast(input, beforeFed, lastSegment, trailingSeparator)) {
                    WeTypeShellState.DropLastOutcome.SEPARATOR_REMOVED ->
                        Log.i("WeType separator removed via drop_last")
                    WeTypeShellState.DropLastOutcome.SEGMENT_UNDONE ->
                        Log.i("WeType segment undone via drop_last word=${lastSegment?.word}")
                    WeTypeShellState.DropLastOutcome.HINT_UNDONE ->
                        Log.i("WeType hint/op undone via drop_last")
                    WeTypeShellState.DropLastOutcome.INPUT_TRIMMED -> Unit
                    WeTypeShellState.DropLastOutcome.RESYNCED ->
                        Log.i("WeType state resynced via drop_last input=$input")
                    WeTypeShellState.DropLastOutcome.MISMATCH -> {
                        Log.w("WeType backspace state mismatch input=$input fed=$beforeFed")
                        return@post
                    }
                }
                if (shell.buffer.isEmpty() && shell.segments.isEmpty()) {
                    resetShellEmpty()
                    return@post
                }
                shell.batch = dropped
                setShellComposing(shell.display())
                pushShellSyllables(dropped)
                pushShellCandidates()
            }
        }
    }

    private fun handleDoubleSpacePeriod(): Boolean {
        if (!XSharedPreferences.getBoolean(DOUBLE_SPACE_PERIOD_SWITCH, false)) {
            lastSpaceTapAt = 0L
            return false
        }
        val now = android.os.SystemClock.uptimeMillis()
        val previous = lastSpaceTapAt
        lastSpaceTapAt = now
        if (previous == 0L || now - previous > DOUBLE_SPACE_PERIOD_MILLIS) return false
        lastSpaceTapAt = 0L
        pipeline.postShellMain {
            if (!editorHost.commitDoubleSpacePeriod()) return@postShellMain
            if (associationVisible) clearAssociations()
        }
        return true
    }

    private fun appendShellChar(ch: Char) {
        val daemon = engineProvider() ?: return
        if (shell.t9) {
            if (ch !in '2'..'9') return
        } else if (!WeTypeShellFormatter.isKeyChar(ch)) {
            return
        }
        val first = shell.buffer.isEmpty()
        val t9 = shell.t9
        val inputContext = if (first) captureInputContext(0) else null
        shell.buffer.append(ch)
        shell.fed.append(ch)
        associationVisible = false
        val gen = shell.generation.incrementAndGet()
        shell.pending++
        setShellComposing(shell.display())
        pipeline.submitFeed {
            try {
                if (first) {
                    applyEngineSwitches(daemon)
                    daemon.setKeyboardType(t9)
                    daemon.reset()
                    inputContext?.let { daemon.setInputContext(it) }
                }
                val accepted = runCatching { daemon.inputAsync(ch.toString(), t9) }.getOrDefault(false)
                if (!accepted) {
                    Log.w("WeType async input rejected ch=$ch")
                    mainHandler.post {
                        if (gen == shell.generation.get()) {
                            shell.batch = null
                            setShellComposing(shell.display())
                            pushShellSyllables(null)
                            pushShellCandidates()
                        }
                    }
                }
            } finally {
                mainHandler.post { if (shell.pending > 0) shell.pending-- }
            }
        }
    }

    fun startGlideComposition(letters: String) {
        val daemon = engineProvider() ?: return
        if (!daemon.isReady) {
            scheduleEngineRetry(daemon)
            return
        }
        shell.t9 = false
        shell.segments.clear()
        shell.buffer.setLength(0)
        shell.buffer.append(letters)
        shell.fed.setLength(0)
        shell.fed.append(letters)
        associationVisible = false
        val inputContext = captureInputContext(0)
        val gen = shell.generation.incrementAndGet()
        setShellComposing(shell.display())
        pipeline.submitFeed {
            applyEngineSwitches(daemon)
            daemon.setKeyboardType(false)
            daemon.reset()
            inputContext?.let { daemon.setInputContext(it) }
            val accepted = runCatching { daemon.inputAsync(letters, false) }.getOrDefault(false)
            if (!accepted) {
                Log.w("WeType glide async input rejected len=${letters.length}")
                mainHandler.post {
                    if (gen == shell.generation.get()) {
                        shell.batch = null
                        setShellComposing(shell.display())
                        pushShellSyllables(null)
                        pushShellCandidates()
                    }
                }
            }
        }
    }

    private fun hintSyllableIndex(index: Int) {
        val daemon = engineProvider() ?: return
        val batch = shell.batch ?: return
        val syllables = batch.syllables
        if (index !in syllables.indices) return
        if (shell.buffer.isEmpty()) return
        val syllable = syllables[index]
        Log.i("WeType shell syllable hint index=$index syllable=$syllable")
        val letters = if (shell.t9) shell.buffer.filter { it in '2'..'9' } else shell.buffer.filter(WeTypeShellFormatter::isKeyChar).toString()
        val gen = shell.generation.incrementAndGet()
        pipeline.submitFeed {
            val hinted = runCatching { daemon.hintSyllable(index) }.getOrNull() ?: return@submitFeed
            mainHandler.post {
                if (gen != shell.generation.get()) return@post
                val hintedInput = hinted.input.filter(WeTypeShellFormatter::isKeyChar)
                if (!shell.t9 && hintedInput.isNotEmpty()) {
                    // Engine's PendingInput is authoritative after a syllable
                    // hint (e.g. ceshi -> cesui); mirror it in both buffers.
                    shell.replaceFed(hintedInput)
                } else {
                    shell.fed.setLength(0)
                    shell.fed.append(letters)
                }
                shell.batch = hinted
                Log.i(
                    "WeType hint applied covers=${hinted.covers.take(6)} " +
                        "words=${hinted.words.take(3)} pending=${shell.buffer.length}"
                )
                setShellComposing(shell.display())
                pushShellSyllables(hinted)
                pushShellCandidates()
            }
        }
    }

    fun handleReadingCandidate(candidate: Any): Boolean {
        if (shell.buffer.isEmpty()) return false
        val syllable = candidateHost.readingSyllable(candidate) ?: return false
        val index = shell.batch?.syllables?.indexOf(syllable) ?: -1
        if (index < 0) return false
        Log.i("WeType shell syllable select \"$syllable\" index=$index")
        hintSyllableIndex(index)
        return true
    }

    fun handleCandidateRemoved(word: String) {
        val index = selectIndices[word]
        if (index == null) {
            Log.w("WeType remove candidate not tracked word=$word")
            return
        }
        val daemon = weTypeEngineProvider() ?: return
        val batchRef = shell.batch ?: engineBatch
        if (batchRef == null) {
            Log.w("WeType remove candidate without batch word=$word")
            return
        }
        val shellMode = shell.batch != null
        val gen = shell.generation.get()
        val reading = lastReading
        Log.i("WeType remove candidate \"$word\" index=$index")
        pipeline.submitFeed {
            val ok = runCatching { daemon.blockCandidate(index, word) }.getOrDefault(false)
            if (!ok) {
                Log.w("WeType remove candidate rejected \"$word\" index=$index")
                return@submitFeed
            }
            mainHandler.post {
                val batch = if (shellMode) {
                    if (gen != shell.generation.get()) return@post
                    shell.batch ?: return@post
                } else {
                    if (lastReading != reading) return@post
                    engineBatch?.takeIf { it === batchRef } ?: return@post
                }
                val pos = batch.words.indexOf(word)
                if (pos < 0) return@post
                val words = ArrayList(batch.words).also { it.removeAt(pos) }
                val indices = ArrayList(batch.indices).also { if (pos < it.size) it.removeAt(pos) }
                val covers = ArrayList(batch.covers).also { if (pos < it.size) it.removeAt(pos) }
                val filtered = batch.copy(words = words, indices = indices, covers = covers)
                if (shellMode) {
                    shell.batch = filtered
                    pushShellCandidates()
                } else {
                    engineBatch = filtered
                    publishCandidates(reading.orEmpty(), filtered)
                }
                Log.i("WeType candidate removed \"$word\" remaining=${words.size}")
            }
        }
    }

    /** Left syllable column (9-key): alternative readings of the current unit. */
    private fun pushShellSyllables(batch: EngineBatch?) =
        candidateHost.showSyllables(batch)

    private fun setShellComposing(text: CharSequence) = candidateHost.setComposing(text)

    private fun inputMatchesFed(input: String, fed: String, t9: Boolean): Boolean {
        if (input.isEmpty() || fed.isEmpty()) return false
        if (t9) {
            val digits = WeTypeShellFormatter.t9DigitsOf(input)
            return digits == fed || (digits.length > fed.length && digits.endsWith(fed))
        }
        return input == fed || (input.length > fed.length && input.endsWith(fed))
    }

    private fun batchMatchesFed(batch: EngineBatch?, fed: String, t9: Boolean): Boolean {
        val input = batch?.input?.trim().orEmpty()
        if (input.isEmpty() || fed.isEmpty()) return false
        if (t9) return WeTypeShellFormatter.t9DigitsOf(input) == fed
        return inputMatchesFed(input, fed, false)
    }

    /**
     * Runs on the feed thread after all queued key feeds and before a commit
     * or candidate selection. Normal input is asynchronous, so the latest
     * candidate event may still be in flight; wait for it only here so commits
     * always use the batch for the current fed input.
     */
    private fun settleBeforeCommit() {
        val daemon = engineProvider() ?: return
        if (!daemon.isReady) return
        val latch = java.util.concurrent.CountDownLatch(1)
        var gen = 0
        var fed = ""
        var t9 = false
        var hasInput = false
        var upToDate = true
        mainHandler.post {
            try {
                gen = shell.generation.get()
                fed = shell.fed.toString()
                t9 = shell.t9
                hasInput = shell.buffer.isNotEmpty()
                upToDate = !hasInput || batchMatchesFed(shell.batch, fed, t9)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(1, java.util.concurrent.TimeUnit.SECONDS)) return
        if (!hasInput || upToDate) return
        val batch = runCatching { daemon.awaitCandidates(fed, t9) }.getOrNull() ?: return
        val applied = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                if (gen == shell.generation.get() && shell.fed.toString() == fed) {
                    shell.batch = batch
                    setShellComposing(shell.display())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                }
            } finally {
                applied.countDown()
            }
        }
        applied.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun pushShellCandidates() {
        val batch = shell.batch ?: return
        val built = buildList(batch) ?: run {
            selectIndices = emptyMap()
            selectCovers = emptyMap()
            emptyList()
        }
        if (!candidateHost.canPublish()) return
        paging.resetForNewBatch()
        val result = candidateHost.publishCandidates(built, built.size > 6) ?: return
        result.onSuccess {
            Log.i(
                "WeType shell candidates ${built.size} input=${batch.input} " +
                    "words=${batch.words.take(4)} covers=${batch.covers.take(4)}"
            )
        }.onFailure { Log.w("WeType shell render failed", it) }
        // WeChat `i0.OnCandidateListUpdate` calls V1(true) after the first
        // page for normal keyboards, prefetching one T1(true) batch in the
        // background. Debounce by a short pause and check the generation so
        // rapid typing never spends engine time on a stale input.
        if (built.size < WeTypeCandidatePaging.MORE_MIN_LOADED) {
            val gen = shell.generation.get()
            mainHandler.postDelayed({
                if (gen == shell.generation.get() &&
                    !paging.isLoading(gen) &&
                    (shell.batch?.words?.size ?: 0) < WeTypeCandidatePaging.MORE_MIN_LOADED
                ) {
                    requestMoreShellCandidates(prefetch = true)
                }
            }, WeTypeCandidatePaging.PREFETCH_DEBOUNCE_MILLIS)
        }
    }

    private fun requestMoreShellCandidates(
        minTotal: Int = 0,
        minPageable: Int = 0,
        prefetch: Boolean = false,
    ) {
        if (!shell.hasComposition()) return
        val base = shell.batch ?: return
        val gen = shell.generation.get()
        val daemon = weTypeEngineProvider() ?: return
        val request = paging.beginRequest(
            gen = gen,
            loaded = base.words.size,
            pageableLoaded = candidateHost.pageableLoadedCount(),
            minTotal = minTotal,
            minPageable = minPageable,
            prefetch = prefetch,
        ) ?: return
        pipeline.submitFeed {
            if (gen != shell.generation.get() || !shell.hasComposition()) {
                mainHandler.post { paging.complete(gen) }
                return@submitFeed
            }
            val more = runCatching {
                daemon.moreCandidates(0, prefetch = request.prefetch)
            }.getOrNull()
            mainHandler.post {
                if (gen != shell.generation.get() || !shell.hasComposition()) {
                    paging.complete(gen)
                    return@post
                }
                if (shell.batch !== base) {
                    paging.complete(gen)
                    return@post
                }
                if (more == null || more.words.isEmpty()) {
                    paging.markEnded(gen)
                    return@post
                }
                val nextIndex = (base.indices.maxOrNull() ?: -1) + 1
                if (nextIndex >= more.words.size) {
                    paging.markEnded(gen)
                    return@post
                }
                val end = more.words.size.coerceAtMost(WeTypeCandidatePaging.MAX_LOADED_CANDIDATES)
                if (nextIndex >= end) {
                    paging.markEnded(gen)
                    return@post
                }
                val suffix = EngineBatch(
                    generation = more.generation,
                    indices = more.indices.subList(nextIndex, end),
                    words = more.words.subList(nextIndex, end),
                    pinyin = more.pinyin,
                    syllables = more.syllables,
                    input = more.input,
                    covers = if (more.covers.size >= end) {
                        more.covers.subList(nextIndex, end)
                    } else {
                        List(end - nextIndex) { 0 }
                    },
                )
                shell.batch = if (end == more.words.size) more else more.copy(
                    indices = more.indices.subList(0, end),
                    words = more.words.subList(0, end),
                    covers = if (more.covers.size >= end) more.covers.subList(0, end) else more.covers,
                )
                val oldIndices = selectIndices
                val oldCovers = selectCovers
                val built = runCatching { buildList(suffix) }.getOrNull()
                if (built != null) {
                    selectIndices = oldIndices + selectIndices
                    selectCovers = oldCovers + selectCovers
                    candidateHost.appendPageableCandidates(built)
                    Log.i(
                        "WeType more candidates appended ${built.size} " +
                            "total=${shell.batch?.words?.size ?: 0} input=${more.input}"
                    )
                } else {
                    selectIndices = oldIndices
                    selectCovers = oldCovers
                }
                pushShellSyllables(shell.batch)
                paging.complete(gen)
                val loadedNow = shell.batch?.words?.size ?: 0
                val continuation = paging.continuation(loadedNow, candidateHost.pageableLoadedCount())
                if (continuation != null) {
                    requestMoreShellCandidates(
                        minTotal = continuation.minTotal,
                        minPageable = continuation.minPageable,
                    )
                }
            }
        }
    }

    private fun commitShell(
        withComposition: Boolean,
        wordOverride: String? = null,
        indexOverride: Int? = null,
    ) {
        if (!editorHost.hasConnection()) return
        pipeline.clearPendingCommitContext()
        val plan = shell.planCommit(
            wordOverride = wordOverride,
            indexOverride = indexOverride,
            selectIndices = selectIndices,
            selectCovers = selectCovers,
        ) ?: return
        when (plan.kind) {
            WeTypeShellState.CommitKind.FINISH_ONLY -> {
                // Nothing pending, only converted segments: finish the composition.
                editorHost.commitWithComposition(plan.text, withComposition)
                setShellComposing("")
                pushShellSyllables(null)
                clearAssociations()
                clearLocalState()
                pipeline.recordPendingCommit("", -1, captureInputContext(0))
            }
            WeTypeShellState.CommitKind.PARTIAL -> {
                // Gboard's decoded-segment model: the chosen word stays inside the
                // composition (shown before the remaining pinyin) until the whole
                // input is resolved; nothing is committed to the editor yet.
                associationVisible = false
                selectIndices = emptyMap()
                selectCovers = emptyMap()
                associationIndices = emptyMap()
                clearAssociations()
                synchronized(engineLock) {
                    engineReading = plan.restFed
                    engineBatch = null
                }
                setShellComposing(plan.display)
                pushShellSyllables(null)
                pipeline.recordPendingCommit(plan.word, plan.index, null)
            }
            WeTypeShellState.CommitKind.FULL -> {
                editorHost.commitWithComposition(plan.text, withComposition)
                setShellComposing("")
                pushShellSyllables(null)
                clearAssociations()
                clearLocalState()
                pipeline.recordPendingCommit(plan.word, plan.index, captureInputContext(0))
            }
        }
    }

    private fun resetShellEmpty() {
        shell.clearComposition()
        associationVisible = false
        setShellComposing(shell.display())
        editorHost.clearComposing()
        pushShellSyllables(null)
        clearAssociations()
        clearLocalState()
        pipeline.submitFeed { engineProvider()?.reset() }
    }

    private fun clearShellComposition() {
        shell.clearComposition()
        pipeline.clearPendingCommit()
        associationVisible = false
        setShellComposing("")
        editorHost.clearComposing()
        pushShellSyllables(null)
        clearAssociations()
        clearLocalState()
        Log.i("WeType pending composition cleared")
    }

    private fun commitShellRaw() {
        if (!editorHost.hasConnection()) return
        val text = shell.rawCommitText()
        if (text.isEmpty()) return
        shell.clearComposition()
        editorHost.commitText(text)
        setShellComposing("")
        pushShellSyllables(null)
        associationVisible = false
        clearAssociations()
        clearLocalState()
        val inputContext = captureInputContext(0)
        if (inputContext != null) {
            pipeline.submitFeed { engineProvider()?.setInputContext(inputContext) }
        }
        Log.i("WeType shell raw committed $text")
    }

    private fun fetch(reading: String): EngineBatch? {
        val daemon = engineProvider() ?: return null
        if (!daemon.isReady) {
            scheduleEngineRetry(daemon)
            return null
        }
        synchronized(engineLock) {
            if (engineReading == reading) return engineBatch
            val previous = engineReading
            val append = previous.isNotEmpty() && reading.startsWith(previous)
            val batch = if (append) {
                if (t9Mode) {
                    daemon.inputT9(reading.substring(previous.length))
                } else {
                    daemon.input(reading.substring(previous.length))
                }
            } else {
                daemon.setKeyboardType(t9Mode)
                applyEngineSwitches(daemon)
                daemon.reset()
                if (t9Mode) daemon.inputT9(reading) else daemon.input(reading)
            }
            engineReading = if (batch == null) "" else reading
            engineBatch = batch
            return batch
        }
    }

    private fun scheduleEngineRetry(engine: PinyinEngine) {
        val now = System.currentTimeMillis()
        if (now < engineRetryAt) return
        engineRetryAt = now + ENGINE_RETRY_MILLIS
        backgroundExecutor.execute { runCatching { engine.ensureStarted() } }
    }

    /**
     * Event push from the native harness: called on the main thread after the
     * engine emits a candidate callback. Late cloud/local updates are pulled
     * from the harness queue via `EV`, replacing fixed-delay polling.
     */
    fun onEngineCandidateEvent(input: String, known: Boolean) {
        val shellInput = shell.fed.toString()
        if (shellInput.isNotEmpty()) {
            if (known && !inputMatchesFed(input, shellInput, shell.t9)) return
            val gen = shell.generation.get()
            val daemon = engineProvider() ?: return
            pipeline.submitFeed {
                if (gen != shell.generation.get() || shell.fed.toString() != shellInput) return@submitFeed
                val batch = runCatching {
                    if (known) daemon.candidatesForInput(shellInput, shell.t9)
                    else daemon.latestQueuedEvent(shellInput)
                }.getOrNull() ?: return@submitFeed
                mainHandler.post {
                    if (gen != shell.generation.get() || shell.fed.toString() != shellInput) return@post
                    if (batch.words == shell.batch?.words && batch.syllables == shell.batch?.syllables) return@post
                    shell.batch = batch
                    setShellComposing(shell.display())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                }
            }
            return
        }
        val reading = lastReading?.takeIf { it.length >= MIN_INPUT_LENGTH } ?: return
        if (known && !input.equals(reading, ignoreCase = true)) return
        val daemon = engineProvider() ?: return
        backgroundExecutor.execute {
            if (lastReading != reading) return@execute
            val batch = runCatching {
                if (known) daemon.candidatesForInput(reading, false)
                else daemon.latestQueuedEvent(reading)
            }.getOrNull() ?: return@execute
            mainHandler.post { publishCandidates(reading, batch) }
        }
    }

    private fun publishCandidates(reading: String, batch: EngineBatch) {
        if (lastReading != reading) return
        if (!candidateHost.canPublish()) return
        val built = buildList(batch) ?: run {
            selectIndices = emptyMap()
            selectCovers = emptyMap()
            emptyList()
        }
        candidateHost.publishCandidates(built, built.size > 6)
            ?.onSuccess { Log.i("WeType cloud refresh shown ${built.size}") }
            ?.onFailure { Log.w("WeType cloud refresh render failed", it) }
    }

    private fun clearAssociations() {
        associationEpoch++
        associationIndices = emptyMap()
        associationVisible = false
        val result = candidateHost.hideAssociations() ?: return
        result.onFailure { Log.w("WeType clear associations failed", it) }
        Log.i("WeType associations hidden")
    }

    private fun showAssociation(batch: EngineBatch) {
        if (!XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true)) return
        if (!candidateHost.canPublish()) return
        val (built, indexMap) = candidateHost.buildAssociationCandidates(batch) ?: return
        associationEpoch++
        associationIndices = indexMap
        candidateHost.showAssociations(built)
            ?.onSuccess {
                associationVisible = true
                Log.i("WeType association shown ${built.size}")
            }
            ?.onFailure { Log.w("WeType association render failed", it) }
        requestCloudAssociation()
    }

    private fun isAssociationVisible(): Boolean = candidateHost.isAssociationVisible()

    fun onEngineCloudEvent() {
        if (shell.hasComposition()) {
            requestCloudInput()
        } else if (associationVisible) {
            requestCloudAssociation()
        }
    }

    private fun requestCloudInput() {
        if (!shell.hasComposition()) return
        val daemon = engineProvider() ?: return
        val input = shell.fed.toString()
        if (input.isEmpty()) return
        val expected = if (shell.t9) {
            val batchInput = shell.batch?.input?.takeIf { it.isNotBlank() } ?: return
            if (!batchMatchesFed(shell.batch, input, true)) return
            batchInput
        } else {
            input
        }
        val gen = shell.generation.get()
        pipeline.submitFeed {
            if (gen != shell.generation.get() || shell.fed.toString() != input) return@submitFeed
            val batch = runCatching { daemon.cloudInput(expected) }.getOrNull() ?: return@submitFeed
            mainHandler.post {
                if (gen != shell.generation.get() || shell.fed.toString() != input) return@post
                if (!shell.hasComposition()) return@post
                if (batch.words == shell.batch?.words && batch.covers == shell.batch?.covers) return@post
                Log.i(
                    "WeType cloud input -> ${batch.words.take(4)} " +
                        "covers=${batch.covers.take(4)}"
                )
                shell.batch = batch
                setShellComposing(shell.display())
                pushShellSyllables(batch)
                pushShellCandidates()
            }
        }
    }

    private fun requestCloudAssociation() {
        if (!associationVisible || !XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true)) return
        if (shell.buffer.isNotEmpty() || shell.fed.isNotEmpty()) return
        val daemon = engineProvider() ?: return
        val epoch = associationEpoch
        val gen = shell.generation.get()
        pipeline.submitFeed {
            if (!associationVisible || epoch != associationEpoch || gen != shell.generation.get()) return@submitFeed
            val batch = runCatching { daemon.cloudAssociation() }.getOrNull() ?: return@submitFeed
            mainHandler.post {
                if (!associationVisible || epoch != associationEpoch || gen != shell.generation.get()) return@post
                if (shell.buffer.isNotEmpty() || shell.fed.isNotEmpty()) return@post
                Log.i("WeType cloud association -> ${batch.words}")
                showAssociation(batch)
            }
        }
    }

    private fun isNewComposition(commitReading: String): Boolean {
        val current = lastReading
        return !current.isNullOrEmpty() && current != commitReading
    }

    private fun buildList(batch: EngineBatch): List<Any>? {
        val result = candidateHost.buildList(batch) ?: return null
        selectIndices = result.selectIndices
        selectCovers = result.selectCovers
        return result.candidates
    }

    /** Clears IME-side state only; the engine session is reset lazily by fetch(). */
    private fun clearLocalState() {
        synchronized(engineLock) {
            engineReading = ""
            engineBatch = null
        }
        lastReading = ""
        selectIndices = emptyMap()
        selectCovers = emptyMap()
        associationIndices = emptyMap()
    }
}
