package io.github.yifeplayte.weboard.activity.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.hook.utils.SYSTEM_SERVER_PACKAGE_NAME
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.theme.MiuixTheme

// The page owns the dialog state; section items can be recycled.
val LocalRestartRequest = compositionLocalOf<(List<String>) -> Unit> { {} }

// Never killall system_server: it reloads by system restart or hot reload, and
// an unrelated "system" process may exist on the device.
@Composable
fun SectionTitle(@StringRes titleId: Int, packages: List<String>) {
    val requestRestart = LocalRestartRequest.current
    val serviceReady = LocalServiceReady.current
    val targets = remember(packages) {
        packages.filter { it != SYSTEM_SERVER_PACKAGE_NAME }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmallTitle(
            text = stringResource(titleId),
            modifier = Modifier.weight(1f),
            textColor = MiuixTheme.colorScheme.onBackgroundVariant,
        )
        if (targets.isNotEmpty() && serviceReady) {
            IconButton(onClick = { requestRestart(targets) }) {
                Icon(
                    imageVector = MiuixIcons.Refresh,
                    contentDescription = stringResource(R.string.restart),
                    tint = MiuixTheme.colorScheme.onBackgroundVariant,
                )
            }
        }
    }
}
