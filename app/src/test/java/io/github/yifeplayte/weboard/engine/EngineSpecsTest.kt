package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineSpecsTest {
    @Test
    fun requiredIsSupported405() {
        val required = EngineSpecs.REQUIRED
        assertEquals("4.0.5", required.version)
        assertEquals(60201, required.versionCode)
        assertEquals(
            required,
            EngineSpecs.bySha256("24F6F70D48AA6C5075378034F1D472BFEDE89124502C3E31643A7B416C0C0546"),
        )
    }

    @Test
    fun unverifiedVersionsAreRejected() {
        assertNull(
            EngineSpecs.bySha256(
                "7b57a5a9ab3aefd30413165f298213961bd201815ab48c6ad205c3b2950a90fb",
            ),
        )
        assertNull(EngineSpecs.bySha256("not-a-hash"))
    }
}
