package io.github.yifeplayte.weboard.activity.pages

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import io.github.yifeplayte.weboard.App
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.activity.dialogs.RestartScopeDialog
import io.github.yifeplayte.weboard.activity.sections.bottomSpacer
import io.github.yifeplayte.weboard.activity.sections.gboard
import io.github.yifeplayte.weboard.activity.ui.LocalRestartRequest
import io.github.yifeplayte.weboard.activity.ui.StatusCard
import io.github.yifeplayte.weboard.activity.ui.WithServiceReady
import io.github.yifeplayte.weboard.engine.EngineImport
import io.github.yifeplayte.weboard.engine.EngineRuntimeStatus
import io.github.yifeplayte.weboard.engine.RuntimeIssue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.yifeplayte.weboard.utils.SharedPreferences.isModuleActivated
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.VerticalScrollBar
import top.yukonga.miuix.kmp.basic.rememberScrollBarAdapter
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@OptIn(ExperimentalScrollBarApi::class)
@Composable
fun HomePage(
    engineImported: Boolean = true,
    startupIssues: List<RuntimeIssue> = emptyList(),
) {
    val context = LocalContext.current
    val lazyListState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val inputBringIntoView = remember { BringIntoViewRequester() }
    var inputFocused by remember { mutableStateOf(false) }
    var runtimeStatus by remember { mutableStateOf<EngineRuntimeStatus?>(null) }

    var serviceReady by remember { mutableStateOf(App.mService != null) }
    DisposableEffect(Unit) {
        val listener = object : App.ServiceStateListener {
            override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                serviceReady = service != null
            }
        }
        App.addServiceStateListener(listener, notifyImmediately = true)
        onDispose {
            App.removeServiceStateListener(listener)
        }
    }

    LaunchedEffect(serviceReady, engineImported) {
        runtimeStatus = if (serviceReady && engineImported) {
            withContext(Dispatchers.IO) { EngineImport.readRuntimeStatus(context) }
        } else {
            null
        }
    }
    var lastNotifiedDetail by remember { mutableStateOf("") }
    LaunchedEffect(runtimeStatus, startupIssues) {
        val status = runtimeStatus
        val issues = status?.issues.orEmpty() + startupIssues
        val detail = buildString {
            if (!status?.engineError.isNullOrBlank()) append(status?.engineError)
            status?.hookFailures.orEmpty().takeIf { it.isNotEmpty() }?.let { append(it.joinToString(",")) }
            if (issues.isNotEmpty()) append(issues.joinToString("\n") { "${it.source}:${it.message}" })
        }
        if (detail.isNotBlank() && detail != lastNotifiedDetail) {
            lastNotifiedDetail = detail
            Toast.makeText(context, R.string.module_status_init_failed_toast, Toast.LENGTH_LONG).show()
        }
    }

    PageScaffold(
        title = stringResource(R.string.app_name),
        modifier = Modifier.imePadding(),
    ) { innerPadding, scrollBehavior ->
        WithServiceReady(serviceReady) {
            var restartTargets by remember { mutableStateOf<List<String>>(emptyList()) }
            val showRestartDialog = remember { mutableStateOf(false) }
            CompositionLocalProvider(
                LocalRestartRequest provides { targets ->
                    restartTargets = targets
                    showRestartDialog.value = true
                }
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = lazyListState,
                        modifier = Modifier
                            .scrollEndHaptic()
                            .overScrollVertical()
                            .nestedScroll(scrollBehavior.nestedScrollConnection)
                            .fillMaxHeight()
                            .onSizeChanged {
                                if (inputFocused) {
                                    coroutineScope.launch { inputBringIntoView.bringIntoView() }
                                }
                            },
                        contentPadding = innerPadding,
                    ) {
                        item {
                            StatusCard(
                                isActive = serviceReady && isModuleActivated,
                                engineImported = engineImported,
                                hookFailures = runtimeStatus?.hookFailures.orEmpty(),
                                engineError = runtimeStatus?.engineError.orEmpty(),
                                issues = runtimeStatus?.issues.orEmpty() + startupIssues,
                            )
                        }
                        gboard(
                            engineImported = engineImported,
                            inputModifier = Modifier.bringIntoViewRequester(inputBringIntoView),
                            onInputFocusChanged = { inputFocused = it },
                        )
                        item {
                            SmallTitle(text = stringResource(R.string.other))
                        }
                        item {
                            val navigate = LocalCloudNavigate.current
                            Card(
                                modifier = Modifier
                                    .padding(horizontal = 12.dp)
                                    .padding(bottom = 12.dp),
                            ) {
                                ArrowPreference(
                                    title = stringResource(R.string.about),
                                    summary = stringResource(R.string.about_summary),
                                    onClick = {
                                        navigate(CloudRoute(CloudPage.ABOUT))
                                    },
                                )
                            }
                        }
                        bottomSpacer()
                    }
                    VerticalScrollBar(
                        adapter = rememberScrollBarAdapter(lazyListState),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight(),
                        trackPadding = innerPadding,
                    )
                }
                RestartScopeDialog(restartTargets, showRestartDialog)
            }
        }
    }
}
