package com.yifeplayte.gboardwetype.activity.sections

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.activity.pages.CloudPage
import com.yifeplayte.gboardwetype.activity.pages.CloudRoute
import com.yifeplayte.gboardwetype.activity.pages.LocalCloudNavigate
import com.yifeplayte.gboardwetype.activity.ui.LocalServiceReady
import com.yifeplayte.gboardwetype.activity.ui.SPSwitch
import com.yifeplayte.gboardwetype.activity.ui.SPWeChatIdentity
import com.yifeplayte.gboardwetype.activity.ui.SectionTitle
import com.yifeplayte.gboardwetype.activity.ui.rememberDismissFocusAction
import com.yifeplayte.gboardwetype.utils.HostApp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference

fun LazyListScope.gboard(
    engineImported: Boolean = true,
    inputModifier: Modifier = Modifier,
    onInputFocusChanged: (Boolean) -> Unit = {},
) {
    item {
        SectionTitle(
            titleId = R.string.gboard,
            packages = listOf(HostApp.PACKAGE),
        )
    }
    item {
        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp)
        ) {
            SPSwitch(
                key = "enable_wetype_kernel",
                titleId = R.string.enable_wetype_kernel,
                summaryId = R.string.enable_wetype_kernel_summary,
                defaultValue = true,
                enabled = engineImported,
            )
            SPSwitch(
                key = "enable_engine_log",
                titleId = R.string.enable_engine_log,
                summaryId = R.string.enable_engine_log_summary,
                defaultValue = false,
                enabled = engineImported,
            )
            SPGboardEntries(engineImported)
        }
    }
    item {
        SmallTitle(text = stringResource(R.string.wechat_identity))
    }
    item {
        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp)
        ) {
            SPWeChatIdentity(engineImported = engineImported)
        }
    }
    item {
        SmallTitle(text = stringResource(R.string.test_input))
    }
    item { TestInputField(inputModifier, onInputFocusChanged) }
}

@Composable
private fun SPGboardEntries(engineImported: Boolean) {
    val navigate = LocalCloudNavigate.current
    val serviceReady = LocalServiceReady.current
    val enabled = engineImported && serviceReady
    ArrowPreference(
        title = stringResource(R.string.plus_settings_title),
        summary = stringResource(R.string.plus_settings_summary),
        enabled = enabled,
        onClick = {
            if (enabled) navigate(CloudRoute(CloudPage.PLUS_SETTINGS))
        },
    )
    ArrowPreference(
        title = stringResource(R.string.aux_input_title),
        summary = stringResource(R.string.aux_input_summary),
        enabled = enabled,
        onClick = {
            if (enabled) navigate(CloudRoute(CloudPage.AUX_INPUT))
        },
    )
    ArrowPreference(
        title = stringResource(R.string.engine_apk_title),
        summary = stringResource(R.string.engine_apk_summary),
        enabled = serviceReady,
        onClick = {
            if (serviceReady) navigate(CloudRoute(CloudPage.ENGINE))
        },
    )
}

@Composable
private fun TestInputField(modifier: Modifier, onFocusChanged: (Boolean) -> Unit) {
    val state = rememberTextFieldState()
    val dismissFocus = rememberDismissFocusAction()
    val serviceReady = LocalServiceReady.current
    TextField(
        state = state,
        label = stringResource(R.string.test_input_placeholder),
        useLabelAsPlaceholder = true,
        enabled = serviceReady,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        onKeyboardAction = KeyboardActionHandler { dismissFocus() },
        modifier = modifier
            .onFocusChanged { onFocusChanged(it.isFocused) }

            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    )
}
