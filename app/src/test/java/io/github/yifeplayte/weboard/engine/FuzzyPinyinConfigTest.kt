package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FuzzyPinyinConfigTest {
    @Test
    fun kotlinConfigMatchesCHeader() {
        val header = listOf(
            File("src/main/cpp/fuzzy_pinyin.h"),
            File("app/src/main/cpp/fuzzy_pinyin.h"),
        ).firstOrNull { it.isFile }
        assertTrue("fuzzy_pinyin.h not found", header != null)
        val text = header!!.readText()

        val enumBits = Regex(
            """WETYPE_FUZZY_([A-Z0-9_]+)\s*=\s*1u\s*<<\s*(\d+)"""
        ).findAll(text).associate { it.groupValues[1].lowercase() to it.groupValues[2].toInt() }

        val rows = Regex(
            """\{"([a-z0-9_]+)",\s*"([a-z0-9_]+)",\s*"[^"]+",\s*WETYPE_FUZZY_([A-Z0-9_]+),\s*([01])\}"""
        ).findAll(text).map { match ->
            val key = match.groupValues[1]
            val flag = match.groupValues[3].lowercase()
            val bit = enumBits[flag] ?: error("missing enum bit for $flag")
            FuzzyPinyinConfig.Pair("fuzzy_$key", 1 shl bit, match.groupValues[4] == "1")
        }.toList()

        assertEquals(FuzzyPinyinConfig.PAIRS, rows)
    }
}
