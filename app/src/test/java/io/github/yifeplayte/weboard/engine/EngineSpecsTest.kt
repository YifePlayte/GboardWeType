package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineSpecsTest {
    @Test
    fun requiredIsSupported402() {
        val required = EngineSpecs.REQUIRED
        assertEquals("4.0.2", required.version)
        assertEquals(60201, required.versionCode)
        assertEquals(
            required,
            EngineSpecs.bySha256("1A8A1F01A50A99C3C4140634E057855B655F0A8F896A071E6487F979E15093BB"),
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
