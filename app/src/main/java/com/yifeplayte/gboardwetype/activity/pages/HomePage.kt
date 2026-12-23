package com.yifeplayte.gboardwetype.activity.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch
import com.yifeplayte.gboardwetype.App
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.activity.dialogs.RestartScopeDialog
import com.yifeplayte.gboardwetype.activity.sections.bottomSpacer
import com.yifeplayte.gboardwetype.activity.sections.gboard
import com.yifeplayte.gboardwetype.activity.ui.LocalRestartRequest
import com.yifeplayte.gboardwetype.activity.ui.StatusCard
import com.yifeplayte.gboardwetype.activity.ui.WithServiceReady
import com.yifeplayte.gboardwetype.utils.SharedPreferences.isModuleActivated
import top.yukonga.miuix.kmp.basic.VerticalScrollBar
import top.yukonga.miuix.kmp.basic.rememberScrollBarAdapter
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@OptIn(ExperimentalScrollBarApi::class)
@Composable
fun HomePage(engineImported: Boolean = true) {
    val lazyListState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val inputBringIntoView = remember { BringIntoViewRequester() }
    var inputFocused by remember { mutableStateOf(false) }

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
                            )
                        }
                        gboard(
                            engineImported = engineImported,
                            inputModifier = Modifier.bringIntoViewRequester(inputBringIntoView),
                            onInputFocusChanged = { inputFocused = it },
                        )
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
