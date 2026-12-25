package io.github.yifeplayte.weboard.activity.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.engine.RuntimeDiagnostics
import io.github.yifeplayte.weboard.engine.RuntimeIssue
import io.github.yifeplayte.weboard.activity.ui.ErrorCard
import io.github.yifeplayte.weboard.activity.ui.refreshTexts
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.DeviceName
import io.github.yifeplayte.weboard.utils.EngineBridge
import io.github.yifeplayte.weboard.utils.EngineProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private val SYNC_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

private val WORD_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

private fun formatSyncTime(value: Long): String? =
    if (value <= 0L) null else SYNC_TIME_FORMATTER.format(Instant.ofEpochMilli(value))

private fun formatWordTime(value: Long): String? =
    if (value <= 0L) null else WORD_TIME_FORMATTER.format(Instant.ofEpochMilli(value))

private data class LearnedWord(
    val word: String,
    val pinyin: String,
    val time: Long,
)

private data class LocalSyncStatus(
    val hasRecord: Boolean,
    val lastPushOkTime: Long,
    val lastPullOkTime: Long,
    val lastUpdateConfigTime: Long,
    val localMsgId: Long,
    val cloudMsgId: Long,
    val learnedAvailable: Boolean,
    val learnedTotal: Int,
    val learnedWords: List<LearnedWord>,
    val hookFailures: List<String> = emptyList(),
    val engineReady: Boolean = true,
    val engineError: String = "",
    val issues: List<RuntimeIssue> = emptyList(),
)

private class SyncSnapshot {
    var status: LocalSyncStatus? = null
    var statusError: String = ""
    var group: WeChatPairing.GroupInfo? = null
    var groupError: String = ""
}

@Composable
fun SyncStatusPage(identityJson: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pullToRefreshState = rememberPullToRefreshState()
    val pullRefreshTexts = refreshTexts()
    val offlineText = stringResource(R.string.sync_status_offline)
    val neverText = stringResource(R.string.sync_status_never)

    var status by remember { mutableStateOf<LocalSyncStatus?>(null) }
    var statusError by remember { mutableStateOf("") }
    var group by remember { mutableStateOf<WeChatPairing.GroupInfo?>(null) }
    var groupError by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(true) }

    val selfUin = remember(identityJson) {
        runCatching { JSONObject(identityJson).optLong("uin") }.getOrDefault(0L)
    }

    fun errorDetail(error: String): String =
        if (error == "engine_offline" || error == "engine_timeout") offlineText else error

    fun load() {
        refreshing = true
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val snap = SyncSnapshot()
                runCatching {
                    EngineBridge.request(context, EngineProtocol.ACTION_SYNC_STATUS)
                }.onSuccess { json ->
                    val words = ArrayList<LearnedWord>()
                    json.optJSONArray("learnedWords")?.let { array ->
                        for (i in 0 until array.length()) {
                            val item = array.optJSONObject(i) ?: continue
                            val word = item.optString("word", "")
                            if (word.isBlank()) continue
                            words.add(
                                LearnedWord(
                                    word = word,
                                    pinyin = item.optString("pinyin", ""),
                                    time = item.optLong("time", 0L),
                                )
                            )
                        }
                    }
                    val hookFailures = ArrayList<String>()
                    json.optJSONArray("hookFailures")?.let { array ->
                        for (i in 0 until array.length()) {
                            val name = array.optString(i, "")
                            if (name.isNotBlank()) hookFailures.add(name)
                        }
                    }
                    snap.status = LocalSyncStatus(
                        hasRecord = json.optBoolean("hasRecord", false),
                        lastPushOkTime = json.optLong("lastPushOkTime", 0L),
                        lastPullOkTime = json.optLong("lastPullOkTime", 0L),
                        lastUpdateConfigTime = json.optLong("lastUpdateConfigTime", 0L),
                        localMsgId = json.optLong("localMsgId", 0L),
                        cloudMsgId = json.optLong("cloudMsgId", 0L),
                        learnedAvailable = json.optBoolean("learnedAvailable", false),
                        learnedTotal = json.optInt("learnedTotal", words.size),
                        learnedWords = words,
                        hookFailures = hookFailures,
                        engineReady = json.optBoolean("engineReady", true),
                        engineError = json.optString("lastError", ""),
                        issues = RuntimeDiagnostics.parseIssues(json),
                    )
                }.onFailure { snap.statusError = it.message.orEmpty() }

                if (identityJson.isNotBlank()) {
                    runCatching {
                        WeChatPairing.fetchGroupInfo(identityJson, DeviceName.forPairing())
                    }.onSuccess { snap.group = it }
                        .onFailure { snap.groupError = it.message.orEmpty() }
                }
                snap
            }
            status = snapshot.status
            statusError = snapshot.statusError
            group = snapshot.group
            groupError = snapshot.groupError
            refreshing = false
        }
    }

    LaunchedEffect(Unit) { load() }

    val hookFailures = status?.hookFailures.orEmpty()
    val engineError = status?.engineError.orEmpty()
    val issues = status?.issues.orEmpty()

    PageScaffold(
        title = stringResource(R.string.sync_status_title),
        onBack = onBack,
    ) { innerPadding, scrollBehavior ->
        PullToRefresh(
            isRefreshing = refreshing,
            onRefresh = { if (!refreshing) load() },
            pullToRefreshState = pullToRefreshState,
            contentPadding = innerPadding,
            refreshTexts = pullRefreshTexts,
        ) {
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
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.sync_status_intro),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }

                item {
                    SmallTitle(text = stringResource(R.string.sync_status_mechanism_section))
                }
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.sync_status_mechanism_text),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }

                item {
                    SmallTitle(text = stringResource(R.string.sync_status_engine_section))
                }
                if (statusError.isNotEmpty()) {
                    item {
                        ErrorCard(
                            detail = errorDetail(statusError),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                } else if (!(refreshing && status == null)) {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            val info = status
                            if (info == null || !info.hasRecord) {
                                Text(
                                    text = stringResource(R.string.sync_status_no_record),
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                ) {
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_last_upload),
                                        value = formatSyncTime(info.lastPushOkTime) ?: neverText,
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_last_pull),
                                        value = formatSyncTime(info.lastPullOkTime) ?: neverText,
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_last_config),
                                        value = formatSyncTime(info.lastUpdateConfigTime) ?: neverText,
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_local_msg),
                                        value = info.localMsgId.toString(),
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_cloud_msg),
                                        value = info.cloudMsgId.toString(),
                                    )
                                }
                            }
                        }
                    }
                }

                if (engineError.isNotEmpty()) {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.sync_status_engine_error, engineError),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }

                if (issues.isNotEmpty()) {
                    item {
                        SmallTitle(text = stringResource(R.string.sync_status_issue_section))
                    }
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.module_status_issue,
                                    issues.joinToString("\n") { "${it.source}: ${it.message}" },
                                ),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }

                if (hookFailures.isNotEmpty()) {
                    item {
                        SmallTitle(text = stringResource(R.string.sync_status_hook_section))
                    }
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.sync_status_hook_degraded,
                                    hookFailures.joinToString(", "),
                                ),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }

                item {
                    SmallTitle(text = stringResource(R.string.sync_status_group_section))
                }
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        when {
                            groupError.isNotEmpty() -> {
                                Text(
                                    text = groupError,
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                            group == null || group?.groupId == 0L -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                ) {
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_group_id),
                                        value = stringResource(R.string.sync_status_not_linked),
                                    )
                                }
                            }
                            else -> {
                                val info = group!!
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                ) {
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_group_id),
                                        value = info.groupId.toString(),
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_func_switch),
                                        value = info.funcSwitch.toString(),
                                    )
                                    StatusRow(
                                        label = stringResource(R.string.sync_status_devices),
                                        value = (info.devices.count { it.uin != selfUin } + 1).toString(),
                                    )
                                }
                            }
                        }
                    }
                }

                if (statusError.isEmpty() && !(refreshing && status == null)) {
                    val info = status
                    if (info != null) {
                        item {
                            SmallTitle(
                                text = if (info.learnedWords.size < info.learnedTotal) {
                                    stringResource(
                                        R.string.sync_status_learned_section_limited,
                                        info.learnedWords.size,
                                        info.learnedTotal,
                                    )
                                } else {
                                    stringResource(
                                        R.string.sync_status_learned_section,
                                        info.learnedTotal,
                                    )
                                },
                            )
                        }
                        if (!info.learnedAvailable) {
                            item {
                                Text(
                                    text = stringResource(R.string.sync_status_learned_unavailable),
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        } else if (info.learnedWords.isEmpty()) {
                            item {
                                Text(
                                    text = stringResource(R.string.sync_status_learned_empty),
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        } else {
                            itemsIndexed(
                                info.learnedWords,
                                key = { index, item -> "$index\u0000${item.word}\u0000${item.pinyin}" },
                            ) { index, item ->
                                val isFirst = index == 0
                                val isLast = index == info.learnedWords.lastIndex
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp)
                                        .padding(
                                            top = if (isFirst) 6.dp else 0.dp,
                                            bottom = if (isLast) 6.dp else 0.dp,
                                        )
                                        .clip(
                                            RoundedCornerShape(
                                                topStart = if (isFirst) 16.dp else 0.dp,
                                                topEnd = if (isFirst) 16.dp else 0.dp,
                                                bottomStart = if (isLast) 16.dp else 0.dp,
                                                bottomEnd = if (isLast) 16.dp else 0.dp,
                                            )
                                        )
                                        .background(MiuixTheme.colorScheme.surfaceContainer),
                                ) {
                                    CompositionLocalProvider(
                                        LocalContentColor provides MiuixTheme.colorScheme.onSurfaceContainer,
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                        ) {
                                            Text(
                                                text = item.word,
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Medium,
                                                lineHeight = 22.sp,
                                            )
                                            if (item.pinyin.isNotBlank() || item.time > 0L) {
                                                Spacer(Modifier.height(2.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        text = item.pinyin,
                                                        fontSize = 12.sp,
                                                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                                                        lineHeight = 16.sp,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                    formatWordTime(item.time)?.let { time ->
                                                        Text(
                                                            text = time,
                                                            fontSize = 11.sp,
                                                            color = MiuixTheme.colorScheme.onBackgroundVariant,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
            textAlign = TextAlign.End,
        )
    }
}
