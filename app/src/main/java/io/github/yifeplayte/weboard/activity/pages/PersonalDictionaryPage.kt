package io.github.yifeplayte.weboard.activity.pages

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
import androidx.compose.foundation.lazy.items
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
import io.github.yifeplayte.weboard.utils.DeviceName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Edit
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private const val USER_WORD_MAX_LENGTH = 20

@Composable
fun PersonalDictionaryPage(identityJson: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val deviceName = remember { DeviceName.forPairing() }
    val addFailedText = stringResource(R.string.personal_dict_add_failed)
    val updateFailedText = stringResource(R.string.personal_dict_update_failed)
    val deleteFailedText = stringResource(R.string.personal_dict_delete_failed)
    val lengthTip = stringResource(R.string.personal_dict_error_length)
    val pullToRefreshState = rememberPullToRefreshState()
    val pullRefreshTexts = refreshTexts()

    var words by remember { mutableStateOf<List<WeChatPairing.UserWord>>(emptyList()) }
    var capacity by remember { mutableStateOf(WeChatPairing.DEFAULT_USER_WORD_CAPACITY) }
    var refreshing by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var actionBusy by remember { mutableStateOf(false) }

    var showEditor by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<WeChatPairing.UserWord?>(null) }
    var editorInput by remember { mutableStateOf("") }
    var editorError by remember { mutableStateOf("") }
    var editorSaving by remember { mutableStateOf(false) }
    val dismissFocus = rememberDismissFocusAction()

    var deleteTarget by remember { mutableStateOf<WeChatPairing.UserWord?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var deleteBusy by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf("") }

    fun loadWords() {
        refreshing = true
        error = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WeChatPairing.fetchUserWords(identityJson, deviceName) }
            }
            refreshing = false
            result.onSuccess {
                words = it.words
                capacity = it.capacity
            }.onFailure {
                words = emptyList()
                error = it.message.orEmpty()
            }
        }
    }

    LaunchedEffect(Unit) { loadWords() }

    fun openAdd() {
        editTarget = null
        editorInput = ""
        editorError = ""
        editorSaving = false
        showEditor = true
    }

    fun openEdit(word: WeChatPairing.UserWord) {
        editTarget = word
        editorInput = word.word
        editorError = ""
        editorSaving = false
        showEditor = true
    }

    val overlays: @Composable () -> Unit = {

    val target = editTarget
    val deleting = deleteTarget
    OverlayDialog(
        title = stringResource(
            if (target == null) R.string.personal_dict_add_title
            else R.string.personal_dict_edit_title
        ),
        show = showEditor,
        onDismissRequest = { if (!editorSaving) showEditor = false },
    ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                TextField(
                    value = editorInput,
                    onValueChange = { value ->
                        editorInput = value
                        editorError = if (value.trim().length > USER_WORD_MAX_LENGTH) {
                            lengthTip
                        } else {
                            ""
                        }
                    },
                    label = stringResource(R.string.personal_dict_placeholder),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { dismissFocus() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (editorError.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = editorError,
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.cancel),
                        onClick = { if (!editorSaving) showEditor = false },
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.personal_dict_save),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (editorSaving) return@TextButton
                            val value = editorInput.trim()
                            val errorMessage = when {
                                value.isEmpty() -> resources.getString(R.string.personal_dict_error_empty)
                                value.length > USER_WORD_MAX_LENGTH -> lengthTip
                                words.any {
                                    it.word == value && it.word != target?.word
                                } -> resources.getString(R.string.personal_dict_error_exists)
                                target == null && words.size >= capacity -> resources.getString(
                                    R.string.personal_dict_error_limit,
                                    capacity,
                                )
                                else -> ""
                            }
                            if (errorMessage.isNotEmpty()) {
                                editorError = errorMessage
                                return@TextButton
                            }
                            if (target != null && target.word == value) {
                                showEditor = false
                                return@TextButton
                            }
                            editorSaving = true
                            editorError = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (target == null) {
                                            WeChatPairing.addUserWord(identityJson, deviceName, value)
                                        } else {
                                            WeChatPairing.updateUserWord(
                                                identityJson, deviceName, target.word, value
                                            )
                                        }
                                    }
                                }
                                editorSaving = false
                                result.onSuccess {
                                    showEditor = false
                                    loadWords()
                                }.onFailure {
                                    editorError = if (target == null) addFailedText else updateFailedText
                                }
                            }
                        },
                    )
                }
            }
        }

    OverlayDialog(
        title = stringResource(R.string.personal_dict_delete_title),
        summary = deleting?.let {
            stringResource(R.string.personal_dict_delete_desc, it.word)
        },
        show = showDelete,
        onDismissRequest = { if (!deleteBusy) showDelete = false },
        onDismissFinished = { if (!showDelete) deleteTarget = null },
    ) {
        deleting?.let { target ->
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                if (deleteError.isNotEmpty()) {
                    Text(
                        text = deleteError,
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.cancel),
                        onClick = { if (!deleteBusy) showDelete = false },
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = stringResource(R.string.personal_dict_delete),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (deleteBusy) return@TextButton
                            deleteBusy = true
                            deleteError = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        WeChatPairing.deleteUserWord(
                                            identityJson, deviceName, target.word
                                        )
                                    }
                                }
                                deleteBusy = false
                                result.onSuccess {
                                    showDelete = false
                                    loadWords()
                                }.onFailure {
                                    deleteError = deleteFailedText
                                }
                            }
                        },
                    )
                }
            }
        }
    }
    }

    PageScaffold(
        title = stringResource(R.string.personal_dict_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = { openAdd() }) {
                Icon(
                    imageVector = MiuixIcons.Add,
                    contentDescription = stringResource(R.string.personal_dict_add),
                    tint = MiuixTheme.colorScheme.onBackground,
                )
            }
        },
        overlay = overlays,
    ) { innerPadding, scrollBehavior ->
        PullToRefresh(
            isRefreshing = refreshing,
            onRefresh = { if (!refreshing) loadWords() },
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
                            text = stringResource(R.string.personal_dict_intro),
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = stringResource(
                                R.string.personal_dict_count,
                                words.size,
                                capacity,
                            ),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onBackgroundVariant,
                        )
                    }
                }
            }

            when {
                refreshing && words.isEmpty() -> {
                    // 首次加载由 PullToRefresh 指示器展示
                }
                error.isNotEmpty() -> {
                    item {
                        ErrorCard(
                            detail = error,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
                words.isEmpty() -> {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = stringResource(R.string.personal_dict_empty_title),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
                else -> {
                    items(words, key = { it.word }) { item ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.word,
                                        fontSize = 16.sp,
                                    )
                                    Text(
                                        text = stringResource(
                                            if (item.source == WeChatPairing.UserWordSource.MANUAL) {
                                                R.string.personal_dict_source_manual
                                            } else {
                                                R.string.personal_dict_source_auto
                                            }
                                        ),
                                        fontSize = 12.sp,
                                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
                                }
                                IconButton(
                                    onClick = { if (!actionBusy) openEdit(item) },
                                ) {
                                    Icon(
                                        imageVector = MiuixIcons.Edit,
                                        contentDescription = stringResource(R.string.personal_dict_edit),
                                        tint = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (!actionBusy) {
                                            deleteTarget = item
                                            deleteError = ""
                                            showDelete = true
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = MiuixIcons.Delete,
                                        contentDescription = stringResource(R.string.personal_dict_delete),
                                        tint = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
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
