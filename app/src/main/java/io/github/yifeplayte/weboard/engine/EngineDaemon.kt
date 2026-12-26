package io.github.yifeplayte.weboard.engine

import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.DeviceName
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Hosts the WeType engine in the process that creates it.
 *
 * In the module that is Gboard's process: the hook extracts the engine closure
 * from the user-imported official WeType APK into the dedicated
 * `app_wetype_engine_guest` directory, then runs the fake-JNI harness
 * in-process. Nothing is written into Gboard's normal files/shared_prefs
 * directories.
 */
class EngineDaemon(
    private val moduleApk: File,
    private val baseDir: File,
    /** Legacy initial values; replaced by the unified identity after migration. */
    private val uin: String = "",
    /** Full paired identity JSON (the single identity for UI and native engine). */
    private val identityJson: String = "",
    /** Forward engine stdout/stderr to logcat instead of discarding it. */
    private val logEnabled: Boolean = false,
    /** Initial 26-key double-pinyin scheme (0 = full pinyin). */
    doublePinSolution: Int = 0,
    /** Pulls the imported APK from the module app when payload needs rebuilding. */
    private val prepareImportedApk: (() -> Unit)? = null,
): PinyinEngine {
    private val assetsDir = File(baseDir, "assets")
    private val dictDir = File(assetsDir, "config/beta")
    private val workDir = File(baseDir, "work")
    private val libDir = File(baseDir, "lib")
    private val lock = Object()

    @Volatile
    private var doublePinSolution: Int = DoublePinConfig.normalize(doublePinSolution)

    @Volatile
    override var isReady = false
        private set

    /** True while the engine starts; IME-side callers must not block on it. */
    @Volatile
    private var starting = false

    private var generation = 0L
    private var lastWords: List<String> = emptyList()
    private var lastIndices: List<Int> = emptyList()

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var hookFailures: List<String> = emptyList()

    fun setHookFailures(failures: Collection<String>) {
        synchronized(lock) {
            hookFailures = failures.toList()
            writeRuntimeStatusLocked()
        }
    }

    private fun writeRuntimeStatusLocked() {
        RuntimeDiagnostics.update(
            baseDir,
            hookFailures = hookFailures,
            engineReady = isReady,
            lastError = lastError.orEmpty(),
        )
    }

    /** Reports a critical runtime issue into the guest runtime-status file. */
    fun reportRuntimeIssue(source: String, message: String, error: Throwable? = null) {
        RuntimeDiagnostics.reportIssue(baseDir, source, message, error)
    }

    /** Clears a previously reported runtime issue after recovery. */
    fun clearRuntimeIssue(source: String) {
        RuntimeDiagnostics.clearIssue(baseDir, source)
    }

    /** Native candidate-event push sink (set by the Gboard adapter). */
    @Volatile
    override var candidateEventSink: ((input: String, known: Boolean) -> Unit)? = null

    /** Native cloud-association push sink (set by the Gboard adapter). */
    @Volatile
    override var cloudEventSink: (() -> Unit)? = null

    /** Latest text around the cursor; reapplied to a new session by the harness. */
    private var pendingContext: EngineInputContext? = null
    private var sentContext: EngineInputContext? = null
    private var pendingProfile: EngineSessionProfile? = null
    private var sentProfile: EngineSessionProfile? = null
    private var pendingGroupSync: Triple<Long, Long, Long>? = null

    /** Latest unified identity used by the engine and UI. */
    @Volatile
    private var activeIdentityJson: String = identityJson
    @Volatile
    private var activeUin: String = uin

    override fun ensureStarted() {
        synchronized(lock) {
            if (isReady) return
            startLocked()
        }
    }

    fun restart() {
        synchronized(lock) {
            stopLocked()
            startLocked()
        }
    }

    override fun input(keys: String): EngineBatch? = if (starting) null else synchronized(lock) {
        if (starting) return@synchronized null
        if (!ensureStartedLocked()) return null
        val normalized = keys.filter { it in 'a'..'z' || it == ';' }
        if (normalized.isEmpty()) return null
        val line = command("B $normalized") ?: return null
        parseBatch(line)
    }

    override fun inputAsync(keys: String, t9: Boolean): Boolean = if (starting) false else synchronized(lock) {
        if (starting || !isReady) return@synchronized false
        val normalized = if (t9) {
            keys.filter { it in '2'..'9' }
        } else {
            keys.filter { it in 'a'..'z' || it == ';' }
        }
        if (normalized.isEmpty()) return@synchronized false
        try {
            // BI/TI are fire-and-forget: the daemon feeds the engine and
            // returns without waiting for candidates. The registered candidate
            // callback pushes the resulting event asynchronously.
            NativeEngine.send((if (t9) "TI " else "BI ") + normalized)
            true
        } catch (t: Throwable) {
            lastError = "engine async input failed: ${t.message}"
            EngineLog.w("WeType async input failed", t)
            false
        }
    }

    override fun awaitCandidates(input: String, t9: Boolean): EngineBatch? = synchronized(lock) {
        if (!isReady || input.isEmpty()) return null
        val normalized = if (t9) input.filter { it in '2'..'9' } else input.filter { it in 'a'..'z' || it == ';' }
        if (normalized.isEmpty()) return null
        val line = command("EW ${if (t9) 1 else 0} $normalized") ?: return null
        if (line == "UNCHANGED") return null
        parseBatch(line)
    }

    /**
     * Pulls the next [count] candidates from the engine iterator (native
     * `MORE <n>`), matching WeChat's incremental `fetchMoreCandidateList`.
     * The reply contains the accumulated candidate cache so indices stay
     * stable for selection.
     */
    fun moreCandidates(count: Int = 0, prefetch: Boolean = false): EngineBatch? = if (starting) null else synchronized(lock) {
        if (starting) return@synchronized null
        if (!ensureStartedLocked()) return null
        val line = command("MORE $count ${if (prefetch) 1 else 0}") ?: return null
        parseBatch(line)
    }

    override fun select(index: Int): Boolean = if (starting) false else synchronized(lock) {
        if (starting) return@synchronized false
        if (!ensureStartedLocked()) return false
        command("S $index") == "OK"
    }

    /**
     * Selects candidate [index]. In spans mode a candidate that only covers a
     * prefix leaves the remaining input pending, and the engine replies with
     * the refreshed candidates for that rest instead of `OK`.
     */
    override fun selectDetailed(index: Int): EngineSelectResult? = if (starting) null else synchronized(lock) {
        if (starting) return@synchronized null
        if (!ensureStartedLocked()) return null
        when (val reply = command("S $index")) {
            null, "ERR", "UNCHANGED" -> null
            "OK" -> EngineSelectResult.All
            // The harness timed out waiting for the engine's remainder
            // candidate event. The selected segment is already recorded by the
            // engine; return an empty batch so the adapter keeps the remaining
            // pending input instead of committing it.
            "PARTIAL" -> EngineSelectResult.Partial(EngineBatch(++generation, emptyList(), emptyList()))
            else -> parseBatch(reply)?.let { EngineSelectResult.Partial(it) }
        }
    }

    /** Selects the keyboard type used by the next session (true = 9-key T9). */
    @Volatile
    private var cloudEnabled = true
    private var plusSmart = true
    private var plusCorrect = true
    private var plusEmoji = true
    private var plusKaomoji = true
    private var fuzzyFlags = 0
    private var englishAutocorrect = true
    private var association = true

    /**
     * Enables/disables the engine's built-in cloud search. The engine reads
     * `SessionConfig.CloudEngineConfig` when a session is created, so the
     * caller must recreate the session (reset()) for a change to take effect.
     */
    override fun setCloudEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (cloudEnabled == enabled) return
            cloudEnabled = enabled
            if (!isReady) return
            command(if (enabled) "CLOUD 1" else "CLOUD 0")
        }
    }

    /** Updates the 拼音 Plus sub-switches (smart spelling/correction/emoji/kaomoji). */
    override fun setPlusOptions(smart: Boolean, correct: Boolean, emoji: Boolean, kaomoji: Boolean) {
        synchronized(lock) {
            if (plusSmart == smart && plusCorrect == correct &&
                plusEmoji == emoji && plusKaomoji == kaomoji
            ) return
            plusSmart = smart
            plusCorrect = correct
            plusEmoji = emoji
            plusKaomoji = kaomoji
            if (!isReady) return
            command(plusCommand())
        }
    }

    private fun plusCommand(): String =
        "PLUS ${if (plusSmart) 1 else 0} ${if (plusCorrect) 1 else 0} " +
            "${if (plusEmoji) 1 else 0} ${if (plusKaomoji) 1 else 0}"

    /** Updates the 辅助输入 switches (fuzzy pinyin mask, English auto-correct, association). */
    override fun setAuxOptions(fuzzyFlags: Int, englishAutocorrect: Boolean, association: Boolean) {
        synchronized(lock) {
            if (this.fuzzyFlags == fuzzyFlags &&
                this.englishAutocorrect == englishAutocorrect &&
                this.association == association
            ) return
            this.fuzzyFlags = fuzzyFlags
            this.englishAutocorrect = englishAutocorrect
            this.association = association
            if (!isReady) return
            command(auxCommand())
        }
    }

    private fun auxCommand(): String =
        "AUX ${Integer.toHexString(fuzzyFlags)} " +
            "${if (englishAutocorrect) 1 else 0} ${if (association) 1 else 0}"

    /**
     * Pushes the server-side device group into the engine's
     * `SessionConfig.GroupSyncInfo`, which is what enables cross-device
     * dictionary / common-phrase sync. A zero group id clears the previous
     * group so a removed device stops syncing; applies on the next session.
     */
    fun setGroupSync(groupId: Long, funcSwitch: Long, hotWordVersion: Long) {
        synchronized(lock) {
            pendingGroupSync = Triple(groupId, funcSwitch, hotWordVersion)
            if (!isReady) return
            command("GROUP $groupId,$funcSwitch,$hotWordVersion")
        }
    }

    /** Reports a finished in-process COS transfer back to the engine. */
    fun cosCompleted(job: Int, code: Int) {
        synchronized(lock) {
            if (!isReady) return
            runCatching { NativeEngine.send("COSDONE $job $code") }
        }
    }

    override fun setKeyboardType(t9: Boolean) {
        synchronized(lock) {
            if (!isReady) return
            command(if (t9) "KB 1" else "KB 0")
        }
    }

    override fun setDoublePinSolution(solution: Int) {
        synchronized(lock) {
            val normalized = DoublePinConfig.normalize(solution)
            if (doublePinSolution == normalized) return
            doublePinSolution = normalized
            if (!isReady) return
            runCatching { command("DP $normalized") }
        }
    }

    override fun setHostState(
        customPhrase: Boolean,
        requestAi: Boolean,
        customEmoji: Boolean,
        alternativeWordsKeyboard: Boolean,
        hardwareKeyboard: Boolean,
        largeScreen: Boolean,
    ) {
        synchronized(lock) {
            if (!isReady) return
            command(
                "HOST ${if (customPhrase) 1 else 0} ${if (requestAi) 1 else 0} " +
                    "${if (customEmoji) 1 else 0} " +
                    "${if (alternativeWordsKeyboard) 1 else 0} " +
                    "${if (hardwareKeyboard) 1 else 0} " +
                    "${if (largeScreen) 1 else 0}"
            )
        }
    }

    /**
     * Official text-around-cursor interface (`WxhldApi.set_text_around_cursor`,
     * client `engine/b.java:1419 D0`). The harness builds a
     * `com/tencent/wxhld/info/TextAroundCursor` and replays it after `C`
     * recreates the session, matching the client's session-change resend.
     */
    override fun setInputContext(context: EngineInputContext) {
        synchronized(lock) {
            pendingContext = context
            if (!isReady) return
            sendContextLocked(context)
        }
    }

    private fun sendContextLocked(context: EngineInputContext) {
        if (sentContext == context) return
        val line = "TC ${context.reason} ${hexField(context.before)} ${hexField(context.on)} " +
            "${hexField(context.after)} ${hexField(context.clipboard)}"
        if (command(line) == "OK") sentContext = context
    }

    override fun setSessionProfile(profile: EngineSessionProfile) {
        synchronized(lock) {
            pendingProfile = profile
            if (!isReady) return
            sendProfileLocked(profile)
        }
    }

    private fun sendProfileLocked(profile: EngineSessionProfile) {
        if (sentProfile == profile) return
        val line = "APP ${hexField(profile.appName)} ${profile.appScene} " +
            "${profile.returnKeyType} ${hexField(profile.textPlaceholder)} ${profile.inputType}"
        if (command(line) == "OK") sentProfile = profile
    }

    private fun hexField(value: String): String {
        if (value.isEmpty()) return "-"
        val bytes = value.toByteArray(Charsets.UTF_8)
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(digits[v ushr 4]).append(digits[v and 0xf])
        }
        return out.toString()
    }

    /** T9 input: sends the 9-key digits ('2'..'9'); the harness expands groups. */
    override fun inputT9(keys: String): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val normalized = keys.filter { it in '2'..'9' }
        if (normalized.isEmpty()) return null
        val line = command("T $normalized") ?: return null
        parseBatch(line)
    }

    /** Official phrase key: process_input "u '" splits T9/26-key pending input. */
    override fun separator(): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("SEP") ?: return null
        if (line == "ERR") return null
        parseBatch(line)
    }

    /**
     * Official backspace: `WxhldApi.drop_last(session, n, null)` lets the
     * engine drop the last [n] pending-input characters itself and recompute
     * candidates, keeping the session/context (WeType's delete key calls
     * `WxEngineMgr.dropLastCharImpl` -> `EngineCallImpl.dropLast`).
     */
    override fun dropLast(n: Int): EngineBatch? = if (starting) null else synchronized(lock) {
        if (starting) return@synchronized null
        if (!ensureStartedLocked()) return null
        val line = command("DL ${n.coerceAtLeast(1)}") ?: return null
        if (line == "ERR") return null
        parseBatch(line)
    }

    /** One engine "common phrase"; `kind` 0 = text, 1 = image. */
    data class HotWord(
        val id: String = "",
        val key: String = "",
        val words: String = "",
        val kind: Int = 0,
        val flag: Int = 0,
        val filePath: String = "",
        val thumb: String = "",
    )

    /**
     * Enumerates one page of common phrases (常用语) by rank. Returns null when
     * the engine is not ready or the harness call failed, so callers can tell
     * "offline" apart from "empty".
     */
    fun hotWordsPage(offset: Int, limit: Int): List<HotWord>? = synchronized(lock) {
        if (!isReady) return null
        val line = command("HOTW $offset,$limit") ?: return null
        if (!line.startsWith("HW")) return null
        line.split('\t').drop(1).mapNotNull { field ->
            val parts = field.split(',', limit = 7)
            if (parts.size < 5) return@mapNotNull null
            val kind = parts[0].toIntOrNull() ?: 0
            val flag = parts[1].toIntOrNull() ?: 0
            val id = decodeHex(parts[2])
            val key = decodeHex(parts[3])
            val words = decodeHex(parts[4])
            val filePath = parts.getOrNull(5)?.let(::decodeHex).orEmpty()
            val thumb = parts.getOrNull(6)?.let(::decodeHex).orEmpty()
            HotWord(id, key, words, kind, flag, filePath, thumb)
        }
    }

    /** Enumerates all common phrases, paging through the engine list. */
    fun allHotWords(pageSize: Int = 50): List<HotWord>? {
        val out = ArrayList<HotWord>()
        val size = pageSize.coerceIn(1, 100)
        var offset = 0
        while (offset < 1000) {
            val page = hotWordsPage(offset, size) ?: return null
            out.addAll(page)
            if (page.size < size) break
            offset += page.size
        }
        return out
    }

    /**
     * Reads the engine's persisted user-dictionary sync state and the
     * automatically learned user dictionary (read-only).
     *
     * Incremental push/pull success times and message ids are persisted in the
     * `!dcsc!CurrentInfoV3` LevelDB entry. `user_dict_upload.bin` stores the
     * silent-upload config state (last update-config time and max message id).
     */
    fun syncStatus(): JSONObject {
        val result = JSONObject()
        result.put("hasRecord", false)
        val file = File(workDir, "userdict/persistent_data/user_dict_upload.bin")
        val bytes = if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
        if (bytes != null && bytes.size >= 24) {
            fun leLong(offset: Int): Long {
                var value = 0L
                for (i in 0 until 8) {
                    value = value or ((bytes[offset + i].toLong() and 0xFF) shl (i * 8))
                }
                return value
            }
            result.put("hasRecord", true)
            result.put("lastUpdateConfigTime", leLong(8))
            result.put("maxMsgId", leLong(16))
        }

        val snapshot = runCatching { UserDictStore.read(workDir) }.getOrNull()
        val info = snapshot?.syncInfo
        if (info != null) {
            result.put("hasRecord", true)
            result.put("lastPushOkTime", info.lastPushOkTime)
            result.put("lastPullOkTime", info.lastPullOkTime)
            result.put("localMsgId", info.localMsgId)
            result.put("cloudMsgId", info.cloudMsgId)
        } else {
            result.put("lastPushOkTime", 0L)
            result.put("lastPullOkTime", 0L)
            result.put("localMsgId", 0L)
            result.put("cloudMsgId", 0L)
        }
        result.put("learnedAvailable", snapshot != null)
        result.put("learnedTotal", snapshot?.total ?: 0)
        val words = JSONArray()
        snapshot?.words?.forEach { learned ->
            words.put(
                JSONObject()
                    .put("word", learned.word)
                    .put("pinyin", learned.pinyin)
                    .put("seq", learned.seq)
                    .put("time", learned.timestamp * 1000L)
            )
        }
        result.put("learnedWords", words)
        result.put("hookFailures", JSONArray(hookFailures))
        result.put("engineReady", isReady)
        result.put("lastError", lastError.orEmpty())
        result.put("issues", RuntimeDiagnostics.issuesJson(baseDir))
        return result
    }

    /**
     * Calls `WxhldApi.set_user_hot_word(info)`. A null [words] deletes the
     * entry (the official `i0.q5` path); pass an existing [id] to edit or
     * change its flag. Returns null when the harness/engine is unavailable.
     */
    fun setHotWord(
        id: String,
        key: String,
        words: String?,
        kind: Int = 0,
        flag: Int = 0,
    ): Boolean? = synchronized(lock) {
        if (!isReady) return null
        val wordToken = if (words == null) "NULL" else hexEncode(words)
        val line = command(
            "HOTWSET $kind $flag ${hexEncode(id)} ${hexEncode(key)} $wordToken"
        ) ?: return null
        when (line) {
            "OK" -> true
            "NO" -> false
            else -> null
        }
    }

    /** Calls `add_word_to_user_block_list` for the candidate at [index]. */
    fun blockCandidate(index: Int, word: String): Boolean = synchronized(lock) {
        if (!isReady) return false
        val line = command("BLK $index ${hexEncode(word)}") ?: return false
        line == "OK"
    }

    /** Backwards-compatible wrapper returning an empty list on failure. */
    fun hotWords(offset: Int = 0, limit: Int = 100): List<HotWord> =
        hotWordsPage(offset, limit).orEmpty()

    private fun hexEncode(value: String): String {
        if (value.isEmpty()) return "-"
        val bytes = value.toByteArray(Charsets.UTF_8)
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(digits[v ushr 4]).append(digits[v and 0x0f])
        }
        return out.toString()
    }

    private fun decodeHex(value: String): String {
        if (value.isEmpty()) return ""
        if (value.length % 2 != 0) return ""
        val bytes = ByteArray(value.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(value[i * 2], 16)
            val lo = Character.digit(value[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return ""
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * Pulls a queued later candidate update for the same input (the engine
     * merges cloud results asynchronously and pushes an event notification).
     */
    override fun candidatesForInput(input: String, t9: Boolean): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("EV ${if (t9) 1 else 0} $input") ?: return null
        if (line == "UNCHANGED") return null
        val batch = parseBatch(line) ?: return null
        if (batch.words.isEmpty()) return null
        batch
    }

    override fun latestQueuedEvent(input: String): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("EV 2 $input") ?: return null
        if (line == "UNCHANGED") return null
        parseBatch(line)?.takeIf { !it.isEmpty }
    }

    /** Applies the selected reading syllable and returns the refreshed candidates. */
    override fun hintSyllable(index: Int): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("SYL $index") ?: return null
        if (!line.startsWith("CAND")) return null
        parseBatch(line)
    }

    /** Candidates the engine suggests after a commit (next-word association). */
    override fun association(): EngineBatch? {
        synchronized(lock) {
            if (!isReady) return null
            val line = command("A") ?: return null
            return parseBatch(line)
        }
    }

    /** Pulls late cloud input candidates (CloudEngineResult type=2) for [input]. */
    override fun cloudInput(input: String): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("CI $input") ?: return null
        if (line == "UNCHANGED") return null
        parseBatch(line)?.takeIf { !it.isEmpty }
    }

    /** Pulls late cloud association candidates and returns the merged strip. */
    override fun cloudAssociation(): EngineBatch? = synchronized(lock) {
        if (!isReady) return null
        val line = command("CA") ?: return null
        if (line == "UNCHANGED") return null
        parseBatch(line)?.takeIf { !it.isEmpty }
    }

    fun currentIdentityJson(): String = activeIdentityJson

    private fun identityProtocol(json: String): Int = runCatching {
        JSONObject(json).optInt("protocol", 0)
    }.getOrDefault(0)

    private fun readGuestIdentity(): String? = runCatching {
        val file = File(baseDir, EngineGuest.IDENTITY_NAME)
        if (file.isFile) file.readText().trim().takeIf { it.isNotEmpty() } else null
    }.getOrNull()

    private fun writeGuestIdentity(json: String) {
        runCatching { File(baseDir, EngineGuest.IDENTITY_NAME).writeText(json) }
            .onSuccess { RuntimeDiagnostics.clearIssue(baseDir, "identity-save") }
            .onFailure {
                EngineLog.w("WeType identity save failed", it)
                RuntimeDiagnostics.reportIssue(
                    baseDir,
                    "identity-save",
                    "identity save failed",
                    it,
                )
            }
    }

    /**
     * Engine network login goes through the real `libime_net` stack. The
     * device code must belong to the same unified identity as [activeUin];
     * otherwise `/oauth_pubkey_v2` rejects the request with HTTP 400 `fail`.
     */
    fun networkLogin(): String? = synchronized(lock) {
        if (!isReady) return null
        val code = runCatching {
            JSONObject(activeIdentityJson).optString("device_code")
        }.getOrDefault("")
        if (code.isBlank()) return null
        command("NL $code")
    }

    override fun reset() {
        synchronized(lock) {
            if (!isReady) return
            runCatching { command(if (cloudEnabled) "CLOUD 1" else "CLOUD 0") }
            runCatching { command(plusCommand()) }
            runCatching { command(auxCommand()) }
            runCatching { command("C") }
            // Harness replays its last TextAroundCursor after C; only resend
            // when a newer context was captured while the old one was active.
            pendingContext?.let { ctx -> if (ctx != sentContext) sendContextLocked(ctx) }
            generation = 0
            lastWords = emptyList()
            lastIndices = emptyList()
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun parseBatch(line: String): EngineBatch? {
        if (!line.startsWith("CAND")) {
            lastWords = emptyList()
            lastIndices = emptyList()
            return EngineBatch(++generation, emptyList(), emptyList())
        }
        val fields = line.split('\t')
        val words = ArrayList<String>(fields.size)
        val indices = ArrayList<Int>(fields.size)
        val covers = ArrayList<Int>(fields.size)
        var pinyin = ""
        var syllables: List<String> = emptyList()
        var input = ""
        for (field in fields.drop(1)) {
            if (field.startsWith("@P:")) {
                pinyin = field.substring(3)
                continue
            }
            if (field.startsWith("@S:")) {
                syllables = field.substring(3).split(',').filter { it.isNotBlank() }
                continue
            }
            if (field.startsWith("@N:")) {
                input = field.substring(3)
                continue
            }
            if (field.isEmpty() || field.startsWith("@")) {
                if (!field.startsWith("@C")) continue
                // Spans mode prefixes each word with the letters it covers.
                val body = field.substring(2)
                val colon = body.indexOf(':')
                if (colon <= 0) continue
                val head = body.substring(0, colon)
                val cover = head.toIntOrNull() ?: continue
                val word = body.substring(colon + 1).replace('\n', ' ').trim()
                if (word.isEmpty()) continue
                indices.add(words.size)
                words.add(word)
                covers.add(cover.coerceAtLeast(0))
                continue
            }
            val word = field.replace('\n', ' ').trim()
            if (word.isEmpty()) continue
            indices.add(words.size)
            words.add(word)
            covers.add(0)
        }
        lastWords = words
        lastIndices = indices
        generation++
        return EngineBatch(
            generation, indices, words, pinyin, syllables, input, covers
        )
    }

    private fun command(line: String): String? {
        if (!isReady) return null
        return try {
            val start = System.nanoTime()
            val reply = NativeEngine.command(line)
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > 300) EngineLog.w("engine command $line took ${ms}ms")
            reply
        } catch (t: Throwable) {
            lastError = "engine command failed: ${t.message}"
            stopLocked()
            null
        } ?: run {
            lastError = "engine returned no response for $line"
            stopLocked()
            null
        }
    }

    private fun ensureStartedLocked(): Boolean = isReady || startLocked()

    private fun startLocked(): Boolean {
        stopLocked()
        starting = true
        try {
            return startOnce()
        } finally {
            starting = false
        }
    }

    private fun startOnce(): Boolean {
        return try {
            prepareFiles()
            val jniLib = File(libDir, "libwxhld_jni.so")
            check(jniLib.isFile) { "engine missing: ${jniLib.absolutePath}" }
            val prefIdentity = activeIdentityJson
            val prefUnified = prefIdentity.isNotBlank() && identityProtocol(prefIdentity) == WeChatPairing.PROTOCOL
            val guestIdentity = readGuestIdentity()?.takeIf {
                identityProtocol(it) == WeChatPairing.PROTOCOL
            }
            val resolvedIdentity = when {
                prefUnified -> prefIdentity
                guestIdentity != null -> guestIdentity
                prefIdentity.isNotBlank() -> runCatching {
                    WeChatPairing.ensureUnifiedIdentity(prefIdentity, DeviceName.forPairing())
                }.onFailure {
                    EngineLog.w("WeType identity migrate failed: ${it.javaClass.simpleName}: ${it.message}", it)
                    RuntimeDiagnostics.reportIssue(
                        baseDir,
                        "identity",
                        "identity migration failed",
                        it,
                    )
                }.getOrNull() ?: prefIdentity
                else -> ""
            }
            if (identityProtocol(resolvedIdentity) == WeChatPairing.PROTOCOL) {
                RuntimeDiagnostics.clearIssue(baseDir, "identity")
            }
            if (resolvedIdentity != prefIdentity) {
                EngineLog.i(
                    "WeType identity " + (if (guestIdentity != null && !prefUnified) "reused" else "migrated") +
                        " protocol=${identityProtocol(resolvedIdentity)}"
                )
            }
            activeIdentityJson = resolvedIdentity
            if (identityProtocol(resolvedIdentity) == WeChatPairing.PROTOCOL) {
                activeUin = runCatching { JSONObject(resolvedIdentity).optLong("uin").toString() }
                    .getOrDefault(activeUin)
                if (guestIdentity != resolvedIdentity) writeGuestIdentity(resolvedIdentity)
            }
            runCatching {
                android.system.Os.setenv("WETYPE_APP_VER", WeTypeProtocol.APP_VER, true)
            }
            runCatching {
                android.system.Os.setenv(
                    "WETYPE_PACKAGE_TYPE",
                    WeTypeProtocol.PACKAGE_TYPE.toString(),
                    true,
                )
            }
            runCatching {
                android.system.Os.setenv(
                    "WETYPE_DOUBLE_PIN",
                    doublePinSolution.toString(),
                    true,
                )
            }
            if (!NativeEngine.start(
                    jniLib.absolutePath,
                    dictDir.absolutePath,
                    assetsDir.absolutePath,
                    workDir.absolutePath,
                    activeUin,
                    logEnabled,
                )
            ) {
                error("engine did not become ready")
            }
            /* 候选带覆盖字母数：部分选词时引擎保留剩余输入并给出剩余候选。 */
            runCatching { NativeEngine.command("OPT spans") }
            NativeEngine.eventListener = { input, known ->
                candidateEventSink?.invoke(input, known)
            }
            NativeEngine.cloudEventListener = {
                cloudEventSink?.invoke()
            }
            /* 官方预热入口（替代送键/选词原型）：warm_up_dict + warm_up_session。 */
            runCatching { NativeEngine.command("WD") }
            runCatching { NativeEngine.command("WS") }
            isReady = true
            lastError = null
            writeRuntimeStatusLocked()
            sentContext = null
            sentProfile = null
            pendingGroupSync?.let { (gid, fs, hv) ->
                runCatching { NativeEngine.command("GROUP $gid,$fs,$hv") }
            }
            pendingContext?.let { sendContextLocked(it) }
            pendingProfile?.let { sendProfileLocked(it) }
            EngineLog.i("WeType engine ready (in-process, $baseDir)")
            true
        } catch (t: Throwable) {
            lastError = t.message
            EngineLog.e("WeType engine start failed", t)
            stopLocked()
            writeRuntimeStatusLocked()
            false
        }
    }

    private fun stopLocked() {
        isReady = false
        NativeEngine.eventListener = null
        NativeEngine.cloudEventListener = null
        runCatching { NativeEngine.stop() }
        generation = 0
        lastWords = emptyList()
        lastIndices = emptyList()
        writeRuntimeStatusLocked()
    }

    private data class ImportedMeta(
        val version: String,
        val sha256: String,
        val size: Long,
        val importId: String,
    )

    private fun payloadReady(marker: File, markerValue: String): Boolean =
        marker.readTextOrNull() == markerValue &&
            File(dictDir, "index.json").isFile &&
            File(libDir, "libwxhld_jni.so").isFile &&
            File(libDir, "libandroi_.so").isFile &&
            File(libDir, "libime_net.so").isFile

    private fun prepareFiles() {
        baseDir.mkdirs()
        RandomAccessFile(File(baseDir, ".prepare.lock"), "rw").use { raf ->
            raf.channel.lock().use { prepareFilesLocked() }
        }
    }

    private fun prepareFilesLocked() {
        val marker = File(baseDir, EngineGuest.MARKER_NAME)
        val imported = readImportedMeta()
            ?: error("engine import metadata missing; open the module app once to refresh the payload")
        val spec = EngineSpecs.bySha256(imported.sha256)
            ?: error("unsupported WeType APK: ${imported.sha256}")
        val markerValue = EngineGuest.importedMarker(
            spec.version,
            imported.sha256,
            imported.importId,
        )
        if (payloadReady(marker, markerValue)) {
            File(baseDir, EngineGuest.APK_NAME).delete()
            copyOwnLibraries()
            markLibrariesReadOnly()
            return
        }
        val apk = File(baseDir, EngineGuest.APK_NAME)
        val pullApk = prepareImportedApk
        if (pullApk != null) {
            runCatching { pullApk() }
                .onFailure { EngineLog.w("WeType engine APK pull failed", it) }
        }
        check(apk.isFile) {
            "imported engine apk missing; open the module app once to refresh the payload"
        }
        // Re-import/replace: drop previously extracted payload from within
        // Gboard's own process before extracting the new APK. Keep the
        // engine's user data when only the extracted payload version changed
        // for the same imported APK.
        val oldMarker = marker.readTextOrNull().orEmpty()
        val sameImport = oldMarker.startsWith(
            "runtime:${spec.version}:${imported.sha256}:${imported.importId}",
        )
        cleanDerivedPayloadLocked(keepWork = sameImport)
        baseDir.mkdirs()
        dictDir.mkdirs()
        workDir.mkdirs()
        libDir.mkdirs()

        EngineLog.i("Importing WeType ${imported.version} engine payload into $baseDir")
        check(sha256(apk) == imported.sha256) { "imported engine apk hash mismatch" }
        extractEngine(apk)
        copyOwnLibraries()
        EnginePatcher.patchLibraries(libDir, spec)
        markLibrariesReadOnly()
        marker.writeText(markerValue)
        apk.delete()
    }

    /**
     * targetSdk 37 on Android 17 rejects System.load() of writable .so files
     * (runtime loading of wetap libraries would otherwise fail with
     * "Attempt to load writable file"). Make extracted libraries read-only.
     */
    private fun markLibrariesReadOnly() {
        libDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".so")) {
                file.setWritable(false, false)
            }
        }
    }

    private fun readImportedMeta(): ImportedMeta? {
        val file = File(baseDir, EngineGuest.META_NAME)
        if (!file.isFile) return null
        return runCatching {
            val json = JSONObject(file.readText())
            ImportedMeta(
                json.getString("version"),
                json.getString("sha256"),
                json.getLong("size"),
                json.optString("importId", ""),
            )
        }.onFailure {
            EngineLog.w("WeType imported engine metadata invalid: ${it.message}")
        }.getOrNull()
    }

    private fun cleanDerivedPayloadLocked(keepWork: Boolean = false) {
        assetsDir.deleteRecursively()
        libDir.deleteRecursively()
        if (!keepWork) workDir.deleteRecursively()
        File(baseDir, EngineGuest.MARKER_NAME).delete()
        File(baseDir, EngineGuest.APK_NAME + ".part").delete()
        File(baseDir, EngineGuest.META_NAME + ".part").delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extractEngine(apk: File) {
        var dictCount = 0
        var libCount = 0
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (entry.isDirectory) continue
                when {
                    name.startsWith("assets/config/beta/") -> {
                        val target = File(dictDir, name.substringAfterLast('/'))
                        copyEntry(zip, entry, target)
                        dictCount++
                    }
                    name.startsWith("lib/arm64-v8a/") && name.endsWith(".so") -> {
                        val base = name.substringAfterLast('/')
                        if (base == "libgwt_engine.so" || base == "libdexkit.so" ||
                            base.startsWith("libandroidx.")
                        ) {
                            continue
                        }
                        copyEntry(zip, entry, File(libDir, base))
                        libCount++
                    }
                }
            }
        }
        if (dictCount == 0 || !File(dictDir, "index.json").isFile ||
            libCount == 0 || !File(libDir, "libwxhld_jni.so").isFile
        ) {
            error("engine apk missing payload (dicts=$dictCount, libs=$libCount)")
        }
    }

    private fun copyOwnLibraries() {
        ZipFile(moduleApk).use { zip ->
            for (name in listOf("libandroi_.so")) {
                val target = File(libDir, name)
                val entry = zip.getEntry("lib/arm64-v8a/$name")
                    ?: error("module missing $name")
                target.delete()
                copyEntry(zip, entry, target)
            }
        }
    }

    private fun copyEntry(zip: ZipFile, entry: java.util.zip.ZipEntry, target: File) {
        val temp = File(target.parentFile, target.name + ".part")
        zip.getInputStream(entry).use { input ->
            temp.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private fun File.readTextOrNull(): String? = runCatching { readText() }.getOrNull()
}
