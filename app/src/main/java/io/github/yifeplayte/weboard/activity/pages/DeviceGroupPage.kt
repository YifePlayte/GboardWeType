package io.github.yifeplayte.weboard.activity.pages

import android.widget.Toast
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.activity.ui.rememberDismissFocusAction
import io.github.yifeplayte.weboard.activity.ui.ErrorCard
import io.github.yifeplayte.weboard.activity.ui.refreshTexts
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.DeviceGroupSync
import io.github.yifeplayte.weboard.utils.DeviceName
import io.github.yifeplayte.weboard.utils.EngineBridge
import io.github.yifeplayte.weboard.utils.EngineProtocol
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Edit
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun DeviceGroupPage(identityJson: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val deviceName = remember { DeviceName.forPairing() }
    val pairDoneTemplate = stringResource(R.string.wechat_pair_done)
    val pairFailedText = stringResource(R.string.wechat_pair_failed)
    val unbindFailedText = stringResource(R.string.device_group_unbind_failed)
    val editFailedText = stringResource(R.string.device_group_edit_failed)

    var identity by remember { mutableStateOf(identityJson) }
    var group by remember { mutableStateOf<WeChatPairing.GroupInfo?>(null) }
    var refreshing by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var notInGroup by remember { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }
    val pullToRefreshState = rememberPullToRefreshState()
    val pullRefreshTexts = refreshTexts()

    var editTarget by remember { mutableStateOf<WeChatPairing.Device?>(null) }
    var showEdit by remember { mutableStateOf(false) }
    var editName by remember { mutableStateOf("") }
    var editError by remember { mutableStateOf("") }

    var unbindTarget by remember { mutableStateOf<WeChatPairing.Device?>(null) }
    var showUnbind by remember { mutableStateOf(false) }
    var unbindError by remember { mutableStateOf("") }

    var showLink by remember { mutableStateOf(false) }
    var linkCode by remember { mutableStateOf("") }
    var linkBusy by remember { mutableStateOf(false) }
    var linkError by remember { mutableStateOf("") }
    val dismissFocus = rememberDismissFocusAction()

    val selfUin = remember(identity) {
        runCatching { JSONObject(identity).optLong("uin") }.getOrDefault(0L)
    }

    fun syncEngineGroup(info: WeChatPairing.GroupInfo, currentIdentity: String) {
        if (currentIdentity.isBlank()) return
        val inGroup = info.groupId > 0L
        val payload = JSONObject()
            .put("groupId", if (inGroup) info.groupId else 0L)
            .put("funcSwitch", if (inGroup) info.funcSwitch else 0L)
            .put("hotWordVersion", if (inGroup) info.hotWordVersion else 0L)
        scope.launch(Dispatchers.IO) {
            runCatching {
                EngineBridge.request(context, EngineProtocol.ACTION_GROUP_SYNC, payload)
            }
        }
    }

    fun loadGroup() {
        val currentIdentity = identity
        if (currentIdentity.isBlank()) {
            refreshing = false
            group = null
            notInGroup = true
            error = ""
            return
        }
        refreshing = true
        error = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WeChatPairing.fetchGroupInfo(currentIdentity, deviceName) }
            }
            refreshing = false
            result.onSuccess { info ->
                group = info
                notInGroup = info.groupId <= 0L
                syncEngineGroup(info, currentIdentity)
            }.onFailure { failure ->
                group = null
                val code = (failure as? WeChatPairing.ApiException)?.code
                if (code == 10013 || code == 10020) {
                    notInGroup = true
                    error = ""
                } else {
                    notInGroup = false
                    error = failure.message.orEmpty()
                }
            }
        }
    }

    LaunchedEffect(identity) {
        DeviceGroupSync.configure(identity, deviceName)
        loadGroup()
    }
    LaunchedEffect(DeviceGroupSync.groupVersion) {
        if (DeviceGroupSync.groupVersion > 0) loadGroup()
    }
    val matchCode = DeviceGroupSync.matchCode
    val matchRemaining = DeviceGroupSync.remainingSeconds
    val reconfirm = DeviceGroupSync.reconfirm
    val matchBusy = DeviceGroupSync.busy
    val matchError = DeviceGroupSync.error
    val pollError = DeviceGroupSync.pollError

    val unknownDeviceName = stringResource(R.string.device_group_unknown_device)
    val displayName: (WeChatPairing.Device) -> String = { device ->
        device.name.trim().ifBlank {
            device.originName.trim().ifBlank {
                if (device.uin == selfUin) deviceName else unknownDeviceName
            }
        }
    }
    val deviceList = remember(group, selfUin, deviceName) {
        val info = group ?: return@remember emptyList()
        val selfInList = info.devices.firstOrNull { it.uin == selfUin }
        val self = selfInList ?: WeChatPairing.Device(
            uin = selfUin,
            name = info.remarkName.ifBlank { deviceName },
            platform = 1,
            bindTime = 0L,
            originName = deviceName,
        )
        listOf(self) + info.devices.filter { it.uin != selfUin }
    }

    val overlays: @Composable () -> Unit = {

    editTarget?.let { target -> OverlayDialog(
            title = stringResource(R.string.device_group_edit_device),
            show = showEdit,
            onDismissRequest = { if (!actionBusy) showEdit = false },
            onDismissFinished = { if (!showEdit) editTarget = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                TextField(
                    value = editName,
                    onValueChange = { value ->
                        if (value.length <= 100) editName = value
                    },
                    label = stringResource(R.string.device_group_edit_device_hint),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { dismissFocus() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (editError.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = editError,
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.cancel),
                        onClick = { if (!actionBusy) showEdit = false },
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.done),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (actionBusy) return@TextButton
                            val newName = editName.trim()
                            if (newName.isEmpty()) {
                                showEdit = false
                                return@TextButton
                            }
                            if (newName == displayName(target)) {
                                showEdit = false
                                return@TextButton
                            }
                            actionBusy = true
                            editError = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        WeChatPairing.updateDeviceRemarkName(
                                            identity, deviceName, target.uin, newName
                                        )
                                    }
                                }
                                actionBusy = false
                                result.onSuccess {
                                    showEdit = false
                                    loadGroup()
                                }.onFailure {
                                    editError = it.message ?: editFailedText
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    unbindTarget?.let { target -> OverlayDialog(
            title = stringResource(R.string.device_group_unbind_title),
            summary = stringResource(
                R.string.device_group_unbind_summary,
                displayName(target),
            ),
            show = showUnbind,
            onDismissRequest = { if (!actionBusy) showUnbind = false },
            onDismissFinished = { if (!showUnbind) unbindTarget = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                if (unbindError.isNotEmpty()) {
                    Text(
                        text = unbindError,
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.cancel),
                        onClick = { if (!actionBusy) showUnbind = false },
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.device_group_unbind_confirm),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (actionBusy) return@TextButton
                            actionBusy = true
                            unbindError = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        WeChatPairing.unbindDevice(identity, deviceName, target.uin)
                                    }
                                }
                                actionBusy = false
                                result.onSuccess {
                                    showUnbind = false
                                    loadGroup()
                                }.onFailure {
                                    unbindError = it.message ?: unbindFailedText
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    OverlayDialog(
            title = stringResource(R.string.device_group_link_title),
            summary = stringResource(R.string.device_group_link_desc),
            show = showLink,
            onDismissRequest = { if (!linkBusy) showLink = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                TextField(
                    value = linkCode,
                    onValueChange = { value ->
                        linkCode = value.filter(Char::isDigit).take(6)
                        linkError = ""
                    },
                    label = stringResource(R.string.device_group_link_hint),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { dismissFocus() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (linkError.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = linkError,
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.cancel),
                        onClick = { if (!linkBusy) showLink = false },
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = if (linkBusy) {
                            stringResource(R.string.device_group_link_running)
                        } else {
                            stringResource(R.string.device_group_link_start)
                        },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (linkBusy || linkCode.length != 6) return@TextButton
                            val ownCode = DeviceGroupSync.matchCode?.code
                            if (!ownCode.isNullOrBlank() && ownCode == linkCode) {
                                linkError = resources.getString(R.string.device_group_match_code_self_error)
                                return@TextButton
                            }
                            linkBusy = true
                            linkError = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        WeChatPairing.pair(
                                            code = linkCode,
                                            deviceName = deviceName,
                                            existingIdentity = identity,
                                        )
                                    }
                                }
                                linkBusy = false
                                result.onSuccess { paired ->
                                    identity = paired.identityJson
                                    mSP.put("wechat_identity", paired.identityJson)
                                    DeviceGroupSync.configure(paired.identityJson, deviceName)
                                    showLink = false
                                    loadGroup()
                                    Toast.makeText(
                                        context,
                                        pairDoneTemplate.format(paired.peerName),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }.onFailure {
                                    linkError = it.message ?: pairFailedText
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    PageScaffold(
        title = stringResource(R.string.device_group_page_title),
        onBack = onBack,
        overlay = overlays,
    ) { innerPadding, scrollBehavior ->
        PullToRefresh(
            isRefreshing = refreshing,
            onRefresh = { if (!refreshing) loadGroup() },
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
                Column(modifier = Modifier.padding(horizontal = 12.dp)) {
                    when {
                        notInGroup -> {
                            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(
                                        text = stringResource(R.string.device_group_kicked_title),
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(R.string.device_group_kicked_summary),
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    TextButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        text = stringResource(R.string.device_group_link_new),
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                        onClick = {
                                            linkCode = ""
                                            linkError = ""
                                            showLink = true
                                        },
                                    )
                                }
                            }
                        }
                        error.isNotEmpty() -> { ErrorCard(
                                detail = error,
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            if (group != null && !notInGroup) {
                item {
                    SmallTitle(
                        text = stringResource(R.string.device_group_my_devices),
                    )
                }
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Column {
                            deviceList.forEach { device ->
                                val isSelf = device.uin == selfUin
                                val name = displayName(device)
                                val origin = device.originName.trim()
                                val detail = if (isSelf) {
                                    stringResource(R.string.device_group_self) +
                                        if (origin.isNotEmpty() && origin != name) " · $origin" else ""
                                } else {
                                    platformLabel(device.platform) +
                                        if (origin.isNotEmpty() && origin != name) " · $origin" else ""
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = name,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            text = detail,
                                            fontSize = 12.sp,
                                            color = MiuixTheme.colorScheme.onBackgroundVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            if (!actionBusy) {
                                                editTarget = device
                                                showEdit = true
                                                editName = name
                                                editError = ""
                                            }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = MiuixIcons.Edit,
                                            contentDescription = stringResource(R.string.personal_dict_edit),
                                            tint = MiuixTheme.colorScheme.onBackgroundVariant,
                                        )
                                    }
                                    if (!isSelf) {
                                        IconButton(
                                            onClick = {
                                                if (!actionBusy) {
                                                    unbindTarget = device
                                                    showUnbind = true
                                                    unbindError = ""
                                                }
                                            },
                                        ) {
                                            Icon(
                                                imageVector = MiuixIcons.Delete,
                                                contentDescription = stringResource(R.string.device_group_unbind_confirm),
                                                tint = MiuixTheme.colorScheme.onBackgroundVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

            }

            if (identity.isNotBlank() && (notInGroup || group != null)) {
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.device_group_match_code_title),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(Modifier.height(8.dp))
                            val code = matchCode
                            if (code == null) {
                                TextButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    text = if (matchBusy) {
                                        stringResource(R.string.device_group_match_code_loading)
                                    } else {
                                        stringResource(R.string.device_group_match_code_show)
                                    },
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    onClick = {
                                        if (!matchBusy) {
                                            DeviceGroupSync.configure(identity, deviceName)
                                            DeviceGroupSync.create()
                                        }
                                    },
                                )
                            } else {
                                Text(
                                    text = code.code.chunked(3).joinToString(" "),
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    text = stringResource(R.string.device_group_match_code_validity),
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    text = stringResource(
                                        R.string.device_group_match_code_remaining,
                                        formatSeconds(matchRemaining),
                                    ),
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.device_group_match_code_desc),
                                    fontSize = 13.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                )
                                val pending = reconfirm
                                if (pending != null) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.device_group_match_code_reconfirm,
                                            pending.peerName.ifBlank {
                                                stringResource(R.string.device_group_unknown_device)
                                            },
                                        ),
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            modifier = Modifier.weight(1f),
                                            text = stringResource(R.string.device_group_match_code_reject),
                                            onClick = { DeviceGroupSync.declineReconfirm() },
                                        )
                                        TextButton(
                                            modifier = Modifier.weight(1f),
                                            text = stringResource(R.string.device_group_match_code_accept),
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            onClick = { DeviceGroupSync.acceptReconfirm() },
                                        )
                                    }
                                }
                                TextButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    text = stringResource(R.string.device_group_match_code_cancel),
                                    onClick = { DeviceGroupSync.cancel() },
                                )
                            }
                            val shownMatchError = matchError.ifBlank { pollError }
                            if (shownMatchError.isNotEmpty()) {
                                Text(
                                    text = shownMatchError,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                )
                            }
                            if (!notInGroup) {
                                Spacer(Modifier.height(4.dp))
                                TextButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    text = stringResource(R.string.device_group_link_new),
                                    onClick = {
                                        linkCode = ""
                                        linkError = ""
                                        showLink = true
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
@Composable
private fun platformLabel(platform: Int): String = when (platform) {
    1 -> "Android"
    2 -> "iOS"
    5 -> "macOS"
    6 -> "Windows"
    else -> stringResource(R.string.device_group_platform_unknown)
}

private fun formatSeconds(seconds: Long): String {
    val m = seconds / 60
    val s = seconds % 60
    return "%d:%02d".format(m, s)
}
