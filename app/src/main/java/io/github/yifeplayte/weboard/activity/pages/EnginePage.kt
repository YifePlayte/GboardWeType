package io.github.yifeplayte.weboard.activity.pages

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.engine.EngineApkMeta
import io.github.yifeplayte.weboard.engine.EngineImport
import io.github.yifeplayte.weboard.engine.EngineSpecs
import io.github.yifeplayte.weboard.activity.ui.rememberServiceReady
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun EnginePage(
    onBack: () -> Unit,
    onImportedChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val serviceReady = rememberServiceReady()
    var meta by remember { mutableStateOf<EngineApkMeta?>(EngineImport.readMeta(context)) }
    var busy by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        clearing = false
        message = null
        Thread {
            val result = EngineImport.importFromUri(context, uri)
            Handler(Looper.getMainLooper()).post {
                busy = false
                clearing = false
                result.onSuccess {
                    meta = it
                    onImportedChanged(true)
                    message = resources.getString(R.string.engine_import_success, it.version)
                }.onFailure {
                    message = resources.getString(
                        R.string.engine_import_failed,
                        it.message ?: it.javaClass.simpleName,
                    )
                }
            }
        }.start()
    }
    PageScaffold(
        title = stringResource(R.string.engine_page_title),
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
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.engine_status_title),
                            fontSize = 15.sp,
                        )
                        val imported = meta
                        Text(
                            text = if (imported != null) {
                                stringResource(R.string.engine_status_installed, imported.version)
                            } else {
                                stringResource(R.string.engine_status_missing)
                            },
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onBackgroundVariant,
                        )
                        if (imported == null) {
                            val required = EngineSpecs.REQUIRED
                            Text(
                                text = stringResource(
                                    R.string.engine_required_version,
                                    required.version,
                                    required.versionCode,
                                ) + "\n" + stringResource(
                                    R.string.engine_required_hash,
                                    required.sha256,
                                ),
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                            )
                        }
                        message?.let {
                            Text(
                                text = it,
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                            )
                        }
                    }
                }
            }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    val busyText = if (busy) {
                        stringResource(
                            if (clearing) R.string.engine_clearing else R.string.engine_importing
                        )
                    } else {
                        ""
                    }
                    ArrowPreference(
                        title = stringResource(
                            if (meta != null) R.string.engine_replace_action
                            else R.string.engine_import_action
                        ),
                        summary = if (busy) busyText else stringResource(R.string.engine_restart_tip),
                        enabled = serviceReady,
                        onClick = {
                            if (serviceReady && !busy) launcher.launch(arrayOf("*/*"))
                        },
                    )
                    if (meta != null && !busy) {
                        ArrowPreference(
                            title = stringResource(R.string.engine_clear_action),
                            enabled = serviceReady,
                            onClick = {
                                if (serviceReady && !busy) {
                                    busy = true
                                    clearing = true
                                    message = null
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching { EngineImport.clear(context) }
                                        }
                                        busy = false
                                        clearing = false
                                        result.onSuccess {
                                            meta = null
                                            onImportedChanged(false)
                                            message = null
                                        }.onFailure {
                                            message = resources.getString(
                                                R.string.engine_clear_failed,
                                                it.message ?: it.javaClass.simpleName,
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
