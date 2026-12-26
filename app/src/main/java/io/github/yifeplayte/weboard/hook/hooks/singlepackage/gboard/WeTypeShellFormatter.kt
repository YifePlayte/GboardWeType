package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

internal data class ShellSegment(val word: String, val raw: String, val fed: String)

/** Pure composition-buffer formatting helpers used by [WeTypeKernel]. */
internal object WeTypeShellFormatter {
    /** 26-key fed char: letters plus the `;` final used by some double-pinyin schemes. */
    fun isKeyChar(ch: Char): Boolean = ch in 'a'..'z' || ch == ';'

    /** Pending pinyin (or T9 prediction) of the uncommitted part. */
    fun pendingDisplay(rawBuffer: String, pinyin: String?, t9: Boolean): String {
        val pinyinValue = pinyin?.takeIf { it.isNotBlank() } ?: return rawBuffer
        val display = if (t9) {
            pinyinValue
        } else {
            // 26 键仅当引擎拼音与输入字母一致时采用引擎音节空格；
            // 纠错/提示改写不一致时仍显示原始输入。
            if (pinyinValue.replace(" ", "") != rawBuffer.filter(::isKeyChar)) {
                return rawBuffer
            }
            pinyinValue
        }
        return insertSeparators(rawBuffer, display)
    }

    /**
     * Inserts shell separators into the displayed pinyin; 9 键与 26 键共用。
     * 按每个 `'` 之前已送按键数映射到拼音字母位置；若该位置引擎已有音节
     * 空格则用 `'` 替换空格（`xi an` → `xi'an`），末尾分隔符直接追加
     * （`ce shi'`）。
     */
    fun insertSeparators(rawBuffer: String, pinyin: String): String {
        if ('\'' !in rawBuffer) return pinyin
        val sepPositions = ArrayList<Int>()
        var fed = 0
        for (ch in rawBuffer) {
            if (ch == '\'') sepPositions.add(fed) else fed++
        }
        if (sepPositions.isEmpty()) return pinyin
        val out = StringBuilder(pinyin.length + sepPositions.size)
        var letters = 0
        var sepIndex = 0
        while (sepIndex < sepPositions.size && sepPositions[sepIndex] == 0) {
            out.append('\'')
            sepIndex++
        }
        var skipSpace = false
        for (ch in pinyin) {
            if (skipSpace && ch == ' ') {
                skipSpace = false
                continue
            }
            skipSpace = false
            out.append(ch)
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch == ';') {
                letters++
                var inserted = false
                while (sepIndex < sepPositions.size && sepPositions[sepIndex] == letters) {
                    out.append('\'')
                    sepIndex++
                    inserted = true
                }
                if (inserted) skipSpace = true
            }
        }
        while (sepIndex < sepPositions.size) {
            out.append('\'')
            sepIndex++
        }
        return out.toString()
    }

    /** Maps ASCII letters to T9 key digits (abc->2 ... wxyz->9). */
    fun t9DigitsOf(letters: String): String {
        val groups = arrayOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz")
        val out = StringBuilder(letters.length)
        for (raw in letters) {
            val ch = raw.lowercaseChar()
            for (i in groups.indices) {
                if (ch in groups[i]) {
                    out.append(('2' + i))
                    break
                }
            }
        }
        return out.toString()
    }

    /** Replaces the fed letters inside the raw buffer, preserving separator characters. */
    fun replaceFedLetters(rawBuffer: String, newFed: String): String {
        val out = StringBuilder(rawBuffer.length + newFed.length)
        var idx = 0
        for (ch in rawBuffer) {
            if (isKeyChar(ch)) {
                if (idx < newFed.length) out.append(newFed[idx++])
            } else {
                out.append(ch)
            }
        }
        while (idx < newFed.length) out.append(newFed[idx++])
        return out.toString()
    }

    /** Drops the first [cover] fed characters (letters or digits) from the buffer. */
    fun remainingBuffer(rawBuffer: String, cover: Int, t9: Boolean): String {
        val out = StringBuilder(rawBuffer.length)
        var seen = 0
        for (ch in rawBuffer) {
            val fed = if (t9) ch.isDigit() else isKeyChar(ch)
            if (fed && seen < cover) {
                seen++
                continue
            }
            out.append(ch)
        }
        return out.toString().trimStart('\'')
    }

    /** Raw keys consumed by the first [cover] fed characters (letters or digits). */
    fun coveredBuffer(rawBuffer: String, cover: Int, t9: Boolean): String {
        val out = StringBuilder(rawBuffer.length)
        var seen = 0
        for (ch in rawBuffer) {
            if (seen >= cover) break
            val fed = if (t9) ch.isDigit() else isKeyChar(ch)
            if (fed) seen++
            out.append(ch)
        }
        return out.toString().trimEnd('\'')
    }

    fun normalize(value: String): String =
        value.lowercase().filter(::isKeyChar)
}
