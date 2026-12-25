package io.github.yifeplayte.weboard.engine

/**
 * Fuzzy-pinyin switches shared by the UI and the engine adapter.
 *
 * Keep in sync with `app/src/main/cpp/fuzzy_pinyin.h`; `FuzzyPinyinConfigTest`
 * parses the C table and fails the build if keys, bits or defaults drift.
 */
object FuzzyPinyinConfig {
    data class Pair(val key: String, val bit: Int, val default: Boolean)

    val PAIRS: List<Pair> = listOf(
        Pair("fuzzy_z_zh", 1 shl 0, true),
        Pair("fuzzy_c_ch", 1 shl 1, true),
        Pair("fuzzy_s_sh", 1 shl 2, true),
        Pair("fuzzy_n_l", 1 shl 3, false),
        Pair("fuzzy_h_f", 1 shl 4, false),
        Pair("fuzzy_r_l", 1 shl 5, false),
        Pair("fuzzy_g_k", 1 shl 6, false),
        Pair("fuzzy_an_ang", 1 shl 7, true),
        Pair("fuzzy_en_eng", 1 shl 8, true),
        Pair("fuzzy_in_ing", 1 shl 9, true),
        Pair("fuzzy_ian_iang", 1 shl 10, false),
        Pair("fuzzy_uan_uang", 1 shl 11, false),
        Pair("fuzzy_on_ong", 1 shl 12, false),
        Pair("fuzzy_eng_ong", 1 shl 13, false),
        Pair("fuzzy_un_ong", 1 shl 14, false),
        Pair("fuzzy_un_iong", 1 shl 15, false),
        Pair("fuzzy_an_ai", 1 shl 16, false),
        Pair("fuzzy_hui_fei", 1 shl 17, false),
        Pair("fuzzy_huang_wang", 1 shl 18, false),
    )
}
