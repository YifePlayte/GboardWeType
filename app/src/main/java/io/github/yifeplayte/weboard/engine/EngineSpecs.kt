package io.github.yifeplayte.weboard.engine

/** Official WeType APK versions that the runtime patcher can prepare. */
data class EngineSpec(
    val version: String,
    val sha256: String,
    val versionCode: Int = 0,
    val md5: String = "",
    val scanSignature: Int,
    val fakeAppenderSite: Int,
    val fakeAppenderAfter: Int,
    val cave: Int,
)

object EngineSpecs {
    val ALL = listOf(
        EngineSpec(
            version = WeTypeProtocol.VERSION_NAME,
            sha256 = "24f6f70d48aa6c5075378034f1d472bfede89124502c3e31643a7b416c0c0546",
            versionCode = WeTypeProtocol.VERSION_CODE,
            md5 = "f231c7de61e2f5b1b4f1a120e813e98a",
            scanSignature = 0x23E707C,
            fakeAppenderSite = 0x203D860,
            fakeAppenderAfter = 0x203D87C,
            cave = 0x5F7FB0,
        ),
    )

    /** The version shown to the user when no engine APK has been imported. */
    val REQUIRED: EngineSpec get() = ALL.first()

    fun bySha256(sha256: String): EngineSpec? =
        ALL.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) }
}
