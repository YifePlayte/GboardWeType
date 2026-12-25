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
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun PlusSettingsPage(onBack: () -> Unit) {
    val serviceReady = rememberServiceReady()
    WithServiceReady(serviceReady) {
        PageScaffold(
            title = stringResource(R.string.plus_settings_title),
            onBack = onBack,
        ) { innerPadding, scrollBehavior ->
            val plusEnabled = remember { mutableStateOf(true) }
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
                            key = "enable_cloud_association",
                            titleId = R.string.plus_master,
                            summaryId = R.string.plus_master_summary,
                            defaultValue = true,
                            switchState = plusEnabled,
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp)
                    ) {
                        val enabled = plusEnabled.value
                        SPSwitch(
                            key = "plus_smart_spelling",
                            titleId = R.string.plus_smart_spelling,
                            summaryId = R.string.plus_smart_spelling_summary,
                            defaultValue = true,
                            enabled = enabled,
                        )
                        SPSwitch(
                            key = "plus_quick_send",
                            titleId = R.string.plus_quick_send,
                            summaryId = R.string.plus_quick_send_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                        SPSwitch(
                            key = "plus_sticker_recommend",
                            titleId = R.string.plus_sticker_recommend,
                            summaryId = R.string.plus_sticker_recommend_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                        SPSwitch(
                            key = "plus_emoji",
                            titleId = R.string.plus_emoji,
                            summaryId = R.string.plus_emoji_summary,
                            defaultValue = true,
                            enabled = enabled,
                        )
                        SPSwitch(
                            key = "plus_kaomoji",
                            titleId = R.string.plus_kaomoji,
                            summaryId = R.string.plus_kaomoji_summary,
                            defaultValue = true,
                            enabled = enabled,
                        )
                        SPSwitch(
                            key = "plus_spelling_correct",
                            titleId = R.string.plus_spelling_correct,
                            summaryId = R.string.plus_spelling_correct_summary,
                            defaultValue = true,
                            enabled = enabled,
                        )
                        SPSwitch(
                            key = "plus_rewrite",
                            titleId = R.string.plus_rewrite,
                            summaryId = R.string.plus_rewrite_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                        SPSwitch(
                            key = "plus_ask_ai",
                            titleId = R.string.plus_ask_ai,
                            summaryId = R.string.plus_ask_ai_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                        SPSwitch(
                            key = "plus_text_polish",
                            titleId = R.string.plus_text_polish,
                            summaryId = R.string.plus_text_polish_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                        SPSwitch(
                            key = "plus_text_poster",
                            titleId = R.string.plus_text_poster,
                            summaryId = R.string.plus_text_poster_summary,
                            defaultValue = false,
                            enabled = false,
                        )
                    }
                }
            }
        }
    }
}
