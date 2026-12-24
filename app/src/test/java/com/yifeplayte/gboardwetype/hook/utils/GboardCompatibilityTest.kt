package com.yifeplayte.gboardwetype.hook.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardCompatibilityTest {
    @Test
    fun acceptsVerifiedVersionWithBuildSuffix() {
        val result = GboardCompatibility.check("18.8.4.1022711984-beta-arm64-v8a")
        assertTrue(result.supported)
        assertEquals(GboardCompatibility.Version(18, 8, 4), result.version)
        assertEquals("", result.message)
    }

    @Test
    fun rejectsUnsupportedOrMalformedVersions() {
        val other = GboardCompatibility.check("18.9.0.1-release-arm64-v8a")
        assertFalse(other.supported)
        assertEquals(GboardCompatibility.Version(18, 9, 0), other.version)
        assertTrue(other.message.contains("Unsupported Gboard version 18.9.0"))
        assertTrue(other.message.contains("18.8.4"))

        val malformed = GboardCompatibility.check("unknown")
        assertFalse(malformed.supported)
        assertNull(malformed.version)
        assertTrue(malformed.message.contains("Unrecognized Gboard version"))
    }
}
