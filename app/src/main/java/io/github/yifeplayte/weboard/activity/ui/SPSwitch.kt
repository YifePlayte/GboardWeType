package io.github.yifeplayte.weboard.activity.ui

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.yifeplayte.weboard.App
import io.github.yifeplayte.weboard.utils.SharedPreferences.get
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import top.yukonga.miuix.kmp.preference.SwitchPreference

val LocalServiceReady = compositionLocalOf { false }

@Composable
fun rememberServiceReady(): Boolean {
    var ready by remember { mutableStateOf(App.mService != null) }
    DisposableEffect(Unit) {
        val listener = object : App.ServiceStateListener {
            override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                ready = service != null
            }
        }
        App.addServiceStateListener(listener, notifyImmediately = true)
        onDispose { App.removeServiceStateListener(listener) }
    }
    return ready
}

@Composable
fun WithServiceReady(serviceReady: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalServiceReady provides serviceReady) {
        content()
    }
}

@Composable
fun SPSwitch(
    key: String,
    title: String? = null,
    summary: String? = null,
    @StringRes titleId: Int? = null,
    @StringRes summaryId: Int? = null,
    defaultValue: Boolean = false,
    enabled: Boolean = true,
    sharedPreferences: SharedPreferences? = null,
    switchState: MutableState<Boolean> = remember { mutableStateOf(defaultValue) }
) {
    val serviceReady = LocalServiceReady.current
    LaunchedEffect(serviceReady) {
        if (serviceReady) {
            (sharedPreferences ?: mSP)?.let { sp -> switchState.value = sp.get(key, defaultValue) }
        }
    }

    val mTitle = title ?: titleId?.let { stringResource(it) } ?: ""
    val mSummary = summary ?: summaryId?.let { stringResource(it) }
    SwitchPreference(
        title = mTitle,
        summary = mSummary,
        checked = switchState.value,
        enabled = enabled && serviceReady,
        onCheckedChange = {
            if (serviceReady) {
                switchState.value = it
                (sharedPreferences ?: mSP).put(key, it)
            }
        }
    )
}
