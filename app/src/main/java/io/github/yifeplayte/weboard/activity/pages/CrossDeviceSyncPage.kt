package io.github.yifeplayte.weboard.activity.pages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yifeplayte.weboard.R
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
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun CrossDeviceSyncPage(identityJson: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deviceName = remember { DeviceName.forPairing() }
    val pullToRefreshState = rememberPullToRefreshState()
    val pullRefreshTexts = refreshTexts()
    val updateFailedText = stringResource(R.string.cross_device_sync_update_failed)

    var group by remember { mutableStateOf<WeChatPairing.GroupInfo?>(null) }
    var funcSwitch by remember { mutableStateOf(0L) }
    var loading by remember { mutableStateOf(true) }
    var updating by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf("") }

    fun load() {
        if (identityJson.isBlank()) {
            group = null
            loading = false
            loadError = ""
            return
        }
        loading = true
        loadError = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WeChatPairing.fetchGroupInfo(identityJson, deviceName) }
            }
            loading = false
            result.onSuccess { info ->
                group = info
                funcSwitch = info.funcSwitch
            }.onFailure { failure ->
                group = null
                loadError = failure.message.orEmpty()
            }
        }
    }

    fun toggle(bit: Long, checked: Boolean) {
        if (updating) return
        val info = group ?: return
        if (info.groupId <= 0L) return
        val current = funcSwitch
        val next = if (checked) current or bit else current and bit.inv()
        if (next == current) return
        funcSwitch = next
        updating = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    WeChatPairing.setGroupFuncSwitch(identityJson, deviceName, info.groupId, next)
                }
            }
            updating = false
            if (result.isSuccess) {
                val updated = info.copy(funcSwitch = next)
                group = updated
                withContext(Dispatchers.IO) {
                    runCatching {
                        EngineBridge.request(
                            context,
                            EngineProtocol.ACTION_GROUP_SYNC,
                            JSONObject()
                                .put("groupId", updated.groupId)
                                .put("funcSwitch", updated.funcSwitch)
                                .put("hotWordVersion", updated.hotWordVersion),
                        )
                    }.onFailure {
                        Log.w("WeBoard", "group sync broadcast failed", it)
                    }
                }
            } else {
                funcSwitch = current
                Toast.makeText(context, updateFailedText, Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(identityJson) { load() }

    DisposableEffect(identityJson, context) {
        val token = EngineBridge.ensureToken()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (token.isBlank()) return
                if (intent.getStringExtra(EngineProtocol.EXTRA_TOKEN) != token) return
                val payload = runCatching {
                    JSONObject(intent.getStringExtra(EngineProtocol.EXTRA_DATA).orEmpty())
                }.getOrNull() ?: return
                val info = group
                if (info == null) {
                    load()
                    return
                }
                val incomingGroupId = payload.optLong("groupId", 0L)
                if (info.groupId <= 0L || incomingGroupId != info.groupId) return
                val incomingSwitch = payload.optLong("funcSwitch", funcSwitch)
                funcSwitch = incomingSwitch
                group = info.copy(
                    funcSwitch = incomingSwitch,
                    hotWordVersion = if (payload.has("hotWordVersion")) {
                        payload.optLong("hotWordVersion", info.hotWordVersion)
                    } else {
                        info.hotWordVersion
                    },
                )
            }
        }
        val filter = IntentFilter(EngineProtocol.ACTION_GROUP_CHANGED)
        val registered = runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        }.isSuccess
        onDispose {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
        }
    }

    PageScaffold(
        title = stringResource(R.string.cross_device_sync_title),
        onBack = onBack,
    ) { innerPadding, scrollBehavior ->
        PullToRefresh(
            isRefreshing = loading,
            onRefresh = { if (!loading) load() },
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
                val info = group
                when {
                    identityJson.isBlank() || (info != null && info.groupId <= 0L) -> {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(
                                        text = stringResource(R.string.cross_device_sync_not_linked),
                                        fontSize = 16.sp,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.cross_device_sync_not_linked_summary,
                                        ),
                                        fontSize = 14.sp,
                                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
                                }
                            }
                        }
                    }

                    info == null -> {
                        if (loadError.isNotEmpty() && !loading) {
                            item {
                                ErrorCard(
                                    detail = loadError,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }

                    else -> {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Column {
                                    SwitchPreference(
                                        title = stringResource(
                                            R.string.cross_device_sync_clipboard_title,
                                        ),
                                        summary = stringResource(
                                            R.string.cross_device_sync_clipboard_summary,
                                        ),
                                        checked = funcSwitch and
                                            WeChatPairing.FUNCTION_SWITCH_CLIPBOARD != 0L,
                                        enabled = !loading && !updating,
                                        onCheckedChange = { checked ->
                                            toggle(
                                                WeChatPairing.FUNCTION_SWITCH_CLIPBOARD,
                                                checked,
                                            )
                                        },
                                    )
                                    SwitchPreference(
                                        title = stringResource(
                                            R.string.cross_device_sync_user_dict_title,
                                        ),
                                        summary = stringResource(
                                            R.string.cross_device_sync_user_dict_summary,
                                        ),
                                        checked = funcSwitch and
                                            WeChatPairing.FUNCTION_SWITCH_USER_DICT != 0L,
                                        enabled = !loading && !updating,
                                        onCheckedChange = { checked ->
                                            toggle(
                                                WeChatPairing.FUNCTION_SWITCH_USER_DICT,
                                                checked,
                                            )
                                        },
                                    )
                                    SwitchPreference(
                                        title = stringResource(
                                            R.string.cross_device_sync_hot_words_title,
                                        ),
                                        summary = stringResource(
                                            R.string.cross_device_sync_hot_words_summary,
                                        ),
                                        checked = funcSwitch and
                                            WeChatPairing.FUNCTION_SWITCH_USER_HOT_WORDS != 0L,
                                        enabled = !loading && !updating,
                                        onCheckedChange = { checked ->
                                            toggle(
                                                WeChatPairing.FUNCTION_SWITCH_USER_HOT_WORDS,
                                                checked,
                                            )
                                        },
                                    )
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
