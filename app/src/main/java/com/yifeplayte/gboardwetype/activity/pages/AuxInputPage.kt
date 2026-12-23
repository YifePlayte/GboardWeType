package com.yifeplayte.gboardwetype.activity.pages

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
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.activity.ui.SPSwitch
import com.yifeplayte.gboardwetype.activity.ui.WithServiceReady
import com.yifeplayte.gboardwetype.activity.ui.rememberServiceReady
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private data class FuzzyItem(val key: String, val titleId: Int, val default: Boolean)

private val FUZZY_ITEMS = listOf(
    FuzzyItem("fuzzy_z_zh", R.string.fuzzy_pinyin_z_zh, true),
    FuzzyItem("fuzzy_c_ch", R.string.fuzzy_pinyin_c_ch, true),
    FuzzyItem("fuzzy_s_sh", R.string.fuzzy_pinyin_s_sh, true),
    FuzzyItem("fuzzy_g_k", R.string.fuzzy_pinyin_g_k, false),
    FuzzyItem("fuzzy_h_f", R.string.fuzzy_pinyin_h_f, false),
    FuzzyItem("fuzzy_n_l", R.string.fuzzy_pinyin_n_l, false),
    FuzzyItem("fuzzy_r_l", R.string.fuzzy_pinyin_r_l, false),
    FuzzyItem("fuzzy_an_ang", R.string.fuzzy_pinyin_an_ang, true),
    FuzzyItem("fuzzy_en_eng", R.string.fuzzy_pinyin_en_eng, true),
    FuzzyItem("fuzzy_in_ing", R.string.fuzzy_pinyin_in_ing, true),
    FuzzyItem("fuzzy_an_ai", R.string.fuzzy_pinyin_an_ai, false),
    FuzzyItem("fuzzy_eng_ong", R.string.fuzzy_pinyin_eng_ong, false),
    FuzzyItem("fuzzy_ian_iang", R.string.fuzzy_pinyin_ian_iang, false),
    FuzzyItem("fuzzy_on_ong", R.string.fuzzy_pinyin_on_ong, false),
    FuzzyItem("fuzzy_uan_uang", R.string.fuzzy_pinyin_uan_uang, false),
    FuzzyItem("fuzzy_un_ong", R.string.fuzzy_pinyin_un_ong, false),
    FuzzyItem("fuzzy_un_iong", R.string.fuzzy_pinyin_un_iong, false),
    FuzzyItem("fuzzy_hui_fei", R.string.fuzzy_pinyin_hui_fei, false),
    FuzzyItem("fuzzy_huang_wang", R.string.fuzzy_pinyin_huang_wang, false),
)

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
                        for (item in FUZZY_ITEMS) {
                            SPSwitch(
                                key = item.key,
                                titleId = item.titleId,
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
