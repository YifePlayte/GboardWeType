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
            sha256 = "1a8a1f01a50a99c3c4140634e057855b655f0a8f896a071e6487f979e15093bb",
            versionCode = WeTypeProtocol.VERSION_CODE,
            md5 = "c7e916d7e4f16696efd46cc8e8c86b24",
            scanSignature = 0x22B33DC,
            fakeAppenderSite = 0x1F52700,
            fakeAppenderAfter = 0x1F5271C,
            cave = 0x5D0B00,
        ),
    )

    /** The version shown to the user when no engine APK has been imported. */
    val REQUIRED: EngineSpec get() = ALL.first()

    fun bySha256(sha256: String): EngineSpec? =
        ALL.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) }
}
