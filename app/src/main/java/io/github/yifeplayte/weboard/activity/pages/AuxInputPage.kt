package io.github.yifeplayte.weboard.activity.pages

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.activity.ui.SPSwitch
import io.github.yifeplayte.weboard.activity.ui.WithServiceReady
import io.github.yifeplayte.weboard.activity.ui.rememberServiceReady
import io.github.yifeplayte.weboard.engine.FuzzyPinyinConfig
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private fun fuzzyTitleRes(key: String): Int = when (key) {
    "fuzzy_z_zh" -> R.string.fuzzy_pinyin_z_zh
    "fuzzy_c_ch" -> R.string.fuzzy_pinyin_c_ch
    "fuzzy_s_sh" -> R.string.fuzzy_pinyin_s_sh
    "fuzzy_g_k" -> R.string.fuzzy_pinyin_g_k
    "fuzzy_h_f" -> R.string.fuzzy_pinyin_h_f
    "fuzzy_n_l" -> R.string.fuzzy_pinyin_n_l
    "fuzzy_r_l" -> R.string.fuzzy_pinyin_r_l
    "fuzzy_an_ang" -> R.string.fuzzy_pinyin_an_ang
    "fuzzy_en_eng" -> R.string.fuzzy_pinyin_en_eng
    "fuzzy_in_ing" -> R.string.fuzzy_pinyin_in_ing
    "fuzzy_an_ai" -> R.string.fuzzy_pinyin_an_ai
    "fuzzy_eng_ong" -> R.string.fuzzy_pinyin_eng_ong
    "fuzzy_ian_iang" -> R.string.fuzzy_pinyin_ian_iang
    "fuzzy_on_ong" -> R.string.fuzzy_pinyin_on_ong
    "fuzzy_uan_uang" -> R.string.fuzzy_pinyin_uan_uang
    "fuzzy_un_ong" -> R.string.fuzzy_pinyin_un_ong
    "fuzzy_un_iong" -> R.string.fuzzy_pinyin_un_iong
    "fuzzy_hui_fei" -> R.string.fuzzy_pinyin_hui_fei
    "fuzzy_huang_wang" -> R.string.fuzzy_pinyin_huang_wang
    else -> error("unknown fuzzy pinyin key: $key")
}

@Composable
fun AuxInputPage(onBack: () -> Unit) {
    val serviceReady = rememberServiceReady()
    val navigate = LocalCloudNavigate.current
    WithServiceReady(serviceReady) {
        PageScaffold(
            title = stringResource(R.string.aux_input_title),
            onBack = onBack,
        ) { innerPadding, scrollBehavior ->
            LazyColumn(
                modifier = Modifier
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .fillMaxSize(),
                contentPadding = innerPadding,
            ) {
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        SPSwitch(
                            key = "enable_double_tap_space",
                            titleId = R.string.aux_double_space,
                            summaryId = R.string.aux_double_space_summary,
                            defaultValue = false,
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        ArrowPreference(
                            title = stringResource(R.string.aux_fuzzy_pinyin),
                            summary = stringResource(R.string.aux_fuzzy_pinyin_summary),
                            enabled = serviceReady,
                            onClick = {
                                if (serviceReady) navigate(CloudRoute(CloudPage.FUZZY_PINYIN))
                            },
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        SPSwitch(
                            key = "enable_english_autocorrect",
                            titleId = R.string.aux_english_autocorrect,
                            summaryId = R.string.aux_english_autocorrect_summary,
                            defaultValue = true,
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        SPSwitch(
                            key = "enable_association",
                            titleId = R.string.aux_association,
                            summaryId = R.string.aux_association_summary,
                            defaultValue = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun FuzzyPinyinPage(onBack: () -> Unit) {
    val serviceReady = rememberServiceReady()
    WithServiceReady(serviceReady) {
        PageScaffold(
            title = stringResource(R.string.fuzzy_pinyin_title),
            onBack = onBack,
        ) { innerPadding, scrollBehavior ->
            val fuzzyEnabled = remember { mutableStateOf(false) }
            LazyColumn(
                modifier = Modifier
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .fillMaxSize(),
                contentPadding = innerPadding,
            ) {
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        SPSwitch(
                            key = "enable_fuzzy_pinyin",
                            titleId = R.string.fuzzy_pinyin_master,
                            summaryId = R.string.fuzzy_pinyin_master_summary,
                            defaultValue = false,
                            switchState = fuzzyEnabled,
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        val enabled = fuzzyEnabled.value
                        for (item in FuzzyPinyinConfig.PAIRS) {
                            SPSwitch(
                                key = item.key,
                                titleId = fuzzyTitleRes(item.key),
                                defaultValue = item.default,
                                enabled = enabled,
                            )
                        }
                    }
                }
            }
        }
    }
}
