package io.github.yifeplayte.weboard.utils

import android.annotation.SuppressLint
import android.os.Build
import java.io.File

/**
 * Commercial device name resolution, following KernelSU's manager home page:
 * vendor market name first, then MANUFACTURER + BRAND + MODEL.
 */
object DeviceName {
    private const val SAMSUNG_FLOATING_FEATURE_CLASS = "com.samsung.android.feature.SemFloatingFeature"
    private const val KEY_SAMSUNG_PRODUCT_NAME = "SEC_FLOATING_FEATURE_SETTINGS_CONFIG_BRAND_NAME"
    private val SAMSUNG_FLOATING_FEATURE_PATHS = listOf(
        "/vendor/etc/floating_feature.xml",
        "/system/etc/floating_feature.xml",
    )

    fun resolve(): String {
        val market = when (Build.MANUFACTURER.orEmpty().lowercase()) {
            "samsung" -> samsungProductName()
            "xiaomi" -> property("ro.product.marketname")
            "oppo", "oneplus", "realme", "oplus" -> property("ro.vendor.oplus.market.name")
            "vivo" -> property("ro.vivo.market.name")
            "honor", "huawei" -> property("ro.config.marketing_name")
            "zte", "nubia" -> property("ro.vendor.product.ztename")
            else -> null
        }?.valid()
        if (market != null) return market

        return buildString {
            append(Build.MANUFACTURER)
            if (!Build.BRAND.equals(Build.MANUFACTURER, ignoreCase = true)) {
                append(" ").append(Build.BRAND)
            }
            append(" ").append(Build.MODEL)
        }.trim()
    }

    fun forPairing(): String = "${resolve()} (Gboard)"

    private fun samsungProductName(): String? {
        val name = floatingFeatureValue() ?: floatingFeatureFile()
        val valid = name?.valid() ?: return null
        return if (valid.startsWith("Samsung", ignoreCase = true)) valid else "Samsung $valid"
    }

    @SuppressLint("PrivateApi")
    private fun floatingFeatureValue(): String? = runCatching {
        val clazz = Class.forName(SAMSUNG_FLOATING_FEATURE_CLASS)
        val instance = clazz.getMethod("getInstance").invoke(null)
        clazz.getMethod("getString", String::class.java)
            .invoke(instance, KEY_SAMSUNG_PRODUCT_NAME) as? String
    }.getOrNull()

    private fun floatingFeatureFile(): String? {
        val pattern = Regex(
            "<$KEY_SAMSUNG_PRODUCT_NAME>\\s*(.*?)\\s*</$KEY_SAMSUNG_PRODUCT_NAME>",
            RegexOption.DOT_MATCHES_ALL,
        )
        return SAMSUNG_FLOATING_FEATURE_PATHS.firstNotNullOfOrNull { path ->
            runCatching {
                pattern.find(File(path).readText())?.groupValues?.getOrNull(1)
            }.getOrNull()
        }
    }

    @SuppressLint("PrivateApi")
    private fun property(key: String): String? = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        clazz.getMethod("get", String::class.java).invoke(null, key) as? String
    }.getOrNull()

    private fun String?.valid(): String? = this?.trim()?.takeIf {
        it.isNotEmpty() &&
            !it.equals(Build.UNKNOWN, ignoreCase = true) &&
            !it.equals("null", ignoreCase = true)
    }
}
