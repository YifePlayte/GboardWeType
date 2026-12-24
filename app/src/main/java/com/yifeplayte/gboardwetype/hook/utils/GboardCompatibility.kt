package com.yifeplayte.gboardwetype.hook.utils

/**
 * Supported Gboard versions and capability matrix for the hook layer.
 *
 * Gboard internal class names/fields are obfuscated per release; only versions
 * listed in [SUPPORTED] have been verified. Unsupported versions disable the
 * kernel with a visible runtime error instead of installing partial hooks.
 */
object GboardCompatibility {
    data class Version(val major: Int, val minor: Int, val patch: Int) {
        override fun toString(): String = "$major.$minor.$patch"
    }

    data class Result(
        val supported: Boolean,
        val version: Version?,
        val message: String,
    )

    /** Verified versions: 18.8.4 (versionName may carry build/variant suffix). */
    val SUPPORTED: List<Version> = listOf(Version(18, 8, 4))

    private val VERSION_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)(?:\..*)?$""")

    fun parse(versionName: String): Version? {
        val match = VERSION_REGEX.matchEntire(versionName.trim()) ?: return null
        return Version(
            match.groupValues[1].toIntOrNull() ?: return null,
            match.groupValues[2].toIntOrNull() ?: return null,
            match.groupValues[3].toIntOrNull() ?: return null,
        )
    }

    fun check(versionName: String): Result {
        val version = parse(versionName)
            ?: return Result(false, null, "Unrecognized Gboard version: $versionName")
        val supported = version in SUPPORTED
        val supportedText = SUPPORTED.joinToString(", ") { it.toString() }
        return Result(
            supported = supported,
            version = version,
            message = if (supported) {
                ""
            } else {
                "Unsupported Gboard version $version (supported: $supportedText)"
            },
        )
    }
}
