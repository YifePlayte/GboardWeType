package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import org.junit.Assert.assertEquals
import org.junit.Test

class WeTypeShellFormatterTest {
    @Test
    fun insertsSeparatorsAtFedPositions() {
        assertEquals("xi'an", WeTypeShellFormatter.insertSeparators("xi'an", "xi an"))
        assertEquals("ce shi'", WeTypeShellFormatter.insertSeparators("ceshi'", "ce shi"))
        assertEquals("ni hao", WeTypeShellFormatter.insertSeparators("nihao", "ni hao"))
        assertEquals("'a", WeTypeShellFormatter.insertSeparators("'a", "a"))
    }

    @Test
    fun mapsT9Digits() {
        assertEquals("64426", WeTypeShellFormatter.t9DigitsOf("nihao"))
        assertEquals("96753", WeTypeShellFormatter.t9DigitsOf("WORLD"))
    }

    @Test
    fun replacesFedLettersPreservingSeparators() {
        assertEquals("ce'sui", WeTypeShellFormatter.replaceFedLetters("ce'shi", "cesui"))
        assertEquals("abc", WeTypeShellFormatter.replaceFedLetters("xy", "abc"))
    }

    @Test
    fun slicesCoveredAndRemainingBuffer() {
        assertEquals("ce", WeTypeShellFormatter.coveredBuffer("ce'shi", 2, false))
        assertEquals("shi", WeTypeShellFormatter.remainingBuffer("ce'shi", 2, false))
        assertEquals("23", WeTypeShellFormatter.coveredBuffer("23'456", 2, true))
        assertEquals("456", WeTypeShellFormatter.remainingBuffer("23'456", 2, true))
    }

    @Test
    fun treatsSemicolonAsInputKeyForDoublePinyin() {
        assertEquals("ni", WeTypeShellFormatter.coveredBuffer("ni;hao", 2, false))
        assertEquals(";hao", WeTypeShellFormatter.remainingBuffer("ni;hao", 2, false))
        assertEquals("xy;z", WeTypeShellFormatter.replaceFedLetters("ab;c", "xy;z"))
        assertEquals("ni;", WeTypeShellFormatter.normalize("NI;"))
        assertEquals("ni;", WeTypeShellFormatter.pendingDisplay("ni;", "ni;", false))
    }

    @Test
    fun normalizesAndDisplaysPending() {
        assertEquals("abc", WeTypeShellFormatter.normalize("A-B C"))
        assertEquals("xi'an", WeTypeShellFormatter.pendingDisplay("xi'an", "xi an", false))
        assertEquals("xi", WeTypeShellFormatter.pendingDisplay("xi", "xi an", false))
        assertEquals("ni hao", WeTypeShellFormatter.pendingDisplay("243", "ni hao", true))
        assertEquals("ni h'ao", WeTypeShellFormatter.pendingDisplay("243'", "ni hao", true))
    }
}
