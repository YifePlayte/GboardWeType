package com.yifeplayte.gboardwetype.activity.dialogs

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.utils.HostRestart
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.LocalDismissState

@Composable
fun RestartScopeDialog(targets: List<String>, showDialog: MutableState<Boolean>) {
    if (targets.isEmpty()) return
    OverlayDialog(
        title = stringResource(R.string.warning),
        summary = stringResource(R.string.restart_scope_tips, targets.joinToString("\n")),
        show = showDialog.value,
        onDismissRequest = { showDialog.value = false },
    ) {
        val dismissState = LocalDismissState.current
        val context = LocalContext.current
        val finishedText = stringResource(R.string.finished)
        Row(
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.cancel),
                onClick = { dismissState?.invoke() }
            )
            Spacer(Modifier.width(20.dp))
            TextButton(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.done),
                colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = {
                    targets.forEach { HostRestart.restart(it) }
                    Toast.makeText(context, finishedText, Toast.LENGTH_SHORT).show()
                    dismissState?.invoke()
                }
            )
        }
    }
}
