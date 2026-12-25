package io.github.yifeplayte.weboard.activity.pages

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.activity.ui.rememberDismissFocusAction
import io.github.yifeplayte.weboard.activity.ui.ErrorCard
import io.github.yifeplayte.weboard.activity.ui.refreshTexts
import io.github.yifeplayte.weboard.engine.EngineDaemon
import io.github.yifeplayte.weboard.utils.EngineBridge
import io.github.yifeplayte.weboard.utils.EngineProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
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
import top.yukonga.miuix.kmp.icon.extended.Pin
import top.yukonga.miuix.kmp.icon.extended.Unpin
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private const val COMMON_PHRASE_MAX_COUNT = 1000
private const val COMMON_PHRASE_MAX_LENGTH = 2000
private const val COMMON_PHRASE_MAX_KEY_LENGTH = 8
private const val COMMON_PHRASE_PAGE_SIZE = 50

internal suspend fun fetchAllCommonPhrases(context: android.content.Context): List<EngineDaemon.HotWord> {
    val result = ArrayList<EngineDaemon.HotWord>()
    var offset = 0
    while (offset < COMMON_PHRASE_MAX_COUNT) {
        val payload = JSONObject()
            .put("offset", offset)
            .put("limit", COMMON_PHRASE_PAGE_SIZE)
        val response = EngineBridge.request(context, EngineProtocol.ACTION_HOTWORDS_LIST, payload)
        val array = response.optJSONArray("words") ?: break
        if (array.length() == 0) break
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            result.add(
                EngineDaemon.HotWord(
                    id = item.optString("id"),
                    key = item.optString("key"),
                    words = item.optString("words"),
                    kind = item.optInt("kind"),
                    flag = item.optInt("flag"),
                    filePath = item.optString("filePath"),
                    thumb = item.optString("thumb"),
                )
            )
        }
        offset += array.length()
        if (array.length() < COMMON_PHRASE_PAGE_SIZE) break
    }
    return result
}

@Composable
fun CommonPhrasesPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val offlineText = stringResource(R.string.common_phrases_offline)
    val deleteFailedText = stringResource(R.string.common_phrases_delete_failed)
    val saveFailedText = stringResource(R.string.common_phrases_save_failed)
    val topFailedText = stringResource(R.string.common_phrases_top_failed)
    val untopFailedText = stringResource(R.string.common_phrases_untop_failed)
    val pullToRefreshState = rememberPullToRefreshState()
    val pullRefreshTexts = refreshTexts()

    var items by remember { mutableStateOf<List<EngineDaemon.HotWord>>(emptyList()) }
    var refreshing by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var offline by remember { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }

    var showEditor by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<EngineDaemon.HotWord?>(null) }
    val contentState = rememberTextFieldState()
    val codeState = rememberTextFieldState()
    val dismissFocus = rememberDismissFocusAction()
    var editorError by remember { mutableStateOf("") }
    var editorSaving by remember { mutableStateOf(false) }

    var deleteTarget by remember { mutableStateOf<EngineDaemon.HotWord?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var deleteBusy by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf("") }

    fun loadPhrases() {
        refreshing = true
        error = ""
        offline = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { fetchAllCommonPhrases(context) }
            }
            refreshing = false
            result.onSuccess {
                items = it
                offline = false
            }.onFailure { failure ->
                items = emptyList()
                offline = failure.message == "engine_offline" || failure.message == "engine_timeout"
                error = failure.message.orEmpty()
            }
        }
    }

    LaunchedEffect(Unit) { loadPhrases() }

    fun openAdd() {
        editTarget = null
        contentState.clearText()
        codeState.clearText()
        editorError = ""
        editorSaving = false
        showEditor = true
    }

    fun openEdit(item: EngineDaemon.HotWord) {
        editTarget = item
        contentState.setTextAndPlaceCursorAtEnd(item.words)
        codeState.setTextAndPlaceCursorAtEnd(item.key)
        editorError = ""
        editorSaving = false
        showEditor = true
    }

    val overlays: @Composable () -> Unit = {

    val target = editTarget
    val deleting = deleteTarget
    OverlayDialog(
        title = stringResource(
            if (target == null) R.string.common_phrases_add_title
            else R.string.common_phrases_edit_title
        ),
        summary = stringResource(R.string.common_phrases_quick_hint),
        show = showEditor,
        onDismissRequest = { if (!editorSaving) showEditor = false },
    ) {
            LaunchedEffect(contentState.text, codeState.text) {
                if (editorError.isNotEmpty()) editorError = ""
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                TextField(
                    state = contentState,
                    inputTransformation = InputTransformation {
                        if (length > COMMON_PHRASE_MAX_LENGTH) {
                            replace(
                                0,
                                length,
                                asCharSequence().take(COMMON_PHRASE_MAX_LENGTH).toString(),
                            )
                        }
                    },
                    label = stringResource(R.string.common_phrases_content_label),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${contentState.text.length}/$COMMON_PHRASE_MAX_LENGTH",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    textAlign = TextAlign.End,
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                )
                Spacer(Modifier.height(6.dp))
                TextField(
                    state = codeState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = InputTransformation {
                        val filtered = asCharSequence()
                            .filter { it != '\n' }
                            .take(COMMON_PHRASE_MAX_KEY_LENGTH)
                            .toString()
                        if (filtered != asCharSequence().toString()) {
                            replace(0, length, filtered)
                        }
                    },
                    label = stringResource(R.string.common_phrases_code_label),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = KeyboardActionHandler { dismissFocus() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (codeState.text.isEmpty()) {
                        stringResource(R.string.common_phrases_code_auto_hint)
                    } else {
                        stringResource(R.string.common_phrases_code_placeholder)
                    },
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(start = 8.dp, top = 4.dp, end = 8.dp),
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
                        text = stringResource(R.string.common_phrases_save),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (editorSaving) return@TextButton
                            val content = contentState.text.toString().trim()
                            val rawCode = codeState.text.toString().replace("\n", "").trim()
                            val errorMessage = when {
                                content.isEmpty() -> resources.getString(R.string.common_phrases_error_empty)
                                content.length > COMMON_PHRASE_MAX_LENGTH ->
                                    resources.getString(R.string.common_phrases_error_length)
                                target == null && items.size >= COMMON_PHRASE_MAX_COUNT ->
                                    resources.getString(
                                        R.string.common_phrases_error_limit,
                                        COMMON_PHRASE_MAX_COUNT,
                                    )
                                items.any {
                                    it.id != target?.id && it.words.trim() == content
                                } -> resources.getString(R.string.common_phrases_error_duplicate)
                                rawCode.isNotEmpty() && rawCode.length < 2 ->
                                    resources.getString(R.string.common_phrases_error_code_short)
                                rawCode.length > COMMON_PHRASE_MAX_KEY_LENGTH ->
                                    resources.getString(R.string.common_phrases_error_length)
                                else -> ""
                            }
                            if (errorMessage.isNotEmpty()) {
                                editorError = errorMessage
                                return@TextButton
                            }
                            val effectiveCode = when {
                                rawCode.isNotEmpty() -> rawCode.lowercase(Locale.ROOT)
                                target != null -> target.key
                                else -> ""
                            }
                            editorSaving = true
                            editorError = ""
                            scope.launch {
                                val result = runCatching {
                                    EngineBridge.request(
                                        context,
                                        EngineProtocol.ACTION_HOTWORDS_SET,
                                        JSONObject()
                                            .put("id", target?.id.orEmpty())
                                            .put("key", effectiveCode)
                                            .put("words", content)
                                            .put("kind", target?.kind ?: 0)
                                            .put("flag", target?.flag ?: 0),
                                    )
                                }
                                editorSaving = false
                                result.onSuccess {
                                    showEditor = false
                                    loadPhrases()
                                }.onFailure {
                                    editorError = saveFailedText
                                }
                            }
                        },
                    )
                }
            }
        }

    OverlayDialog(
        title = stringResource(R.string.common_phrases_delete_title),
        summary = deleting?.let { item ->
            stringResource(
                R.string.common_phrases_delete_summary,
                item.words.ifEmpty {
                    if (item.kind == 1) stringResource(R.string.common_phrases_image) else ""
                },
            )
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
                        text = stringResource(R.string.common_phrases_delete),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            if (deleteBusy) return@TextButton
                            deleteBusy = true
                            deleteError = ""
                            scope.launch {
                                val result = runCatching {
                                    EngineBridge.request(
                                        context,
                                        EngineProtocol.ACTION_HOTWORDS_DELETE,
                                        JSONObject()
                                            .put("id", target.id)
                                            .put("key", target.key)
                                            .put("kind", target.kind)
                                            .put("flag", target.flag),
                                    )
                                }
                                deleteBusy = false
                                result.onSuccess {
                                    showDelete = false
                                    loadPhrases()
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
        title = stringResource(R.string.common_phrases_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = { openAdd() }) {
                Icon(
                    imageVector = MiuixIcons.Add,
                    contentDescription = stringResource(R.string.common_phrases_add),
                    tint = MiuixTheme.colorScheme.onBackground,
                )
            }
        },
        overlay = overlays,
    ) { innerPadding, scrollBehavior ->
        PullToRefresh(
            isRefreshing = refreshing,
            onRefresh = { if (!refreshing) loadPhrases() },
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
                            text = stringResource(R.string.common_phrases_intro),
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                }
            }

            if (refreshing && items.isEmpty()) {
                // 首次加载由 PullToRefresh 指示器展示
            } else if (error.isNotEmpty()) {
                item {
                    ErrorCard(
                        detail = if (offline) offlineText else error,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            } else if (items.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.common_phrases_empty),
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                itemsIndexed(items, key = { _, item -> item.id.ifBlank { item.key + "\u0000" + item.words } }) { index, item ->
                    val isFirst = index == 0
                    val isLast = index == items.lastIndex
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(top = if (isFirst) 6.dp else 0.dp, bottom = if (isLast) 6.dp else 0.dp)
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
                        androidx.compose.runtime.CompositionLocalProvider(
                            LocalContentColor provides MiuixTheme.colorScheme.onSurfaceContainer,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.words.ifEmpty {
                                        if (item.kind == 1) stringResource(R.string.common_phrases_image) else ""
                                    },
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    lineHeight = 22.sp,
                                )
                                Text(
                                    text = item.key,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (actionBusy) return@IconButton
                                    actionBusy = true
                                    val newFlag = if (item.flag == 1) 0 else 1
                                    val wasPinned = item.flag == 1
                                    scope.launch {
                                        val result = runCatching {
                                            EngineBridge.request(
                                                context,
                                                EngineProtocol.ACTION_HOTWORDS_SET,
                                                JSONObject()
                                                    .put("id", item.id)
                                                    .put("key", item.key)
                                                    .put("words", item.words)
                                                    .put("kind", item.kind)
                                                    .put("flag", newFlag),
                                            )
                                        }
                                        actionBusy = false
                                        result.onSuccess { loadPhrases() }
                                            .onFailure {
                                                Toast.makeText(
                                                    context,
                                                    if (wasPinned) untopFailedText else topFailedText,
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = if (item.flag == 1) MiuixIcons.Unpin else MiuixIcons.Pin,
                                    contentDescription = stringResource(
                                        if (item.flag == 1) {
                                            R.string.common_phrases_untop
                                        } else {
                                            R.string.common_phrases_top
                                        }
                                    ),
                                    tint = MiuixTheme.colorScheme.onBackgroundVariant,
                                )
                            }
                            IconButton(
                                onClick = { if (!actionBusy) openEdit(item) },
                            ) {
                                Icon(
                                    imageVector = MiuixIcons.Edit,
                                    contentDescription = stringResource(R.string.common_phrases_edit),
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
                                    contentDescription = stringResource(R.string.common_phrases_delete),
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
