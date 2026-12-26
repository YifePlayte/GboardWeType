package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.inputmethodservice.InputMethodService
import io.github.yifeplayte.weboard.engine.DoublePinConfig
import io.github.yifeplayte.weboard.engine.FuzzyPinyinConfig
import io.github.yifeplayte.weboard.engine.PinyinEngine
import io.github.yifeplayte.weboard.hook.utils.XSharedPreferences

/** Maps module settings and host UI state onto the engine's option commands. */
internal object WeTypeEngineConfig {
    const val CLOUD_SWITCH = "enable_cloud_association"
    const val PLUS_SMART_SPELLING = "plus_smart_spelling"
    const val PLUS_SPELLING_CORRECT = "plus_spelling_correct"
    const val PLUS_EMOJI = "plus_emoji"
    const val PLUS_KAOMOJI = "plus_kaomoji"
    const val ASSOCIATION_SWITCH = "enable_association"
    const val FUZZY_PINYIN_SWITCH = "enable_fuzzy_pinyin"
    const val ENGLISH_AUTOCORRECT_SWITCH = "enable_english_autocorrect"

    fun apply(
        daemon: PinyinEngine,
        imeService: InputMethodService?,
        hardwareKeyboardMode: Boolean,
    ) {
        daemon.setCloudEnabled(XSharedPreferences.getBoolean(CLOUD_SWITCH, true))
        daemon.setPlusOptions(
            smart = XSharedPreferences.getBoolean(PLUS_SMART_SPELLING, true),
            correct = XSharedPreferences.getBoolean(PLUS_SPELLING_CORRECT, true),
            emoji = XSharedPreferences.getBoolean(PLUS_EMOJI, true),
            kaomoji = XSharedPreferences.getBoolean(PLUS_KAOMOJI, true),
        )
        var fuzzyMask = 0
        if (XSharedPreferences.getBoolean(FUZZY_PINYIN_SWITCH, false)) {
            for (pair in FuzzyPinyinConfig.PAIRS) {
                if (XSharedPreferences.getBoolean(pair.key, pair.default)) {
                    fuzzyMask = fuzzyMask or pair.bit
                }
            }
        }
        daemon.setAuxOptions(
            fuzzyFlags = fuzzyMask,
            englishAutocorrect = XSharedPreferences.getBoolean(ENGLISH_AUTOCORRECT_SWITCH, true),
            association = XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true),
        )
        daemon.setDoublePinSolution(
            DoublePinConfig.normalize(XSharedPreferences.getInt(DoublePinConfig.KEY, 0))
        )
        val config = runCatching { imeService?.resources?.configuration }.getOrNull()
        // WeType hardware.i.b() 初始为 false，仅当真实实体键盘按键事件进入
        // （HardwareKeyProcessor.b: "ime is changing to hardware mode"）才置 true，
        // 并在 onConfigurationChanged / onViewClicked 时置回 false。
        val largeScreen = config != null && (
            config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE ||
                config.smallestScreenWidthDp >= 600
            )
        daemon.setHostState(
            // WeType 的自定义短语编辑、请求 AI、自定义表情与替代词键盘界面
            // 在 Gboard 宿主中均未实现，按未激活处理。
            customPhrase = false,
            requestAi = false,
            customEmoji = false,
            alternativeWordsKeyboard = false,
            hardwareKeyboard = hardwareKeyboardMode,
            largeScreen = largeScreen,
        )
    }
}
