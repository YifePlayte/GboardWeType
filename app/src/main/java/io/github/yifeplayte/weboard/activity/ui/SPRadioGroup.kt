package io.github.yifeplayte.weboard.activity.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.yifeplayte.weboard.utils.SharedPreferences.get
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import top.yukonga.miuix.kmp.preference.RadioButtonPreference

data class SPRadioOption(
    val value: String,
    @StringRes val titleId: Int,
    @StringRes val summaryId: Int,
)

@Composable
fun SPRadioGroup(
    key: String,
    defaultValue: String,
    options: List<SPRadioOption>,
) {
    val serviceReady = LocalServiceReady.current
    var selected by remember { mutableStateOf(defaultValue) }
    LaunchedEffect(serviceReady) {
        if (serviceReady) {
            mSP?.let { sp -> selected = sp.get(key, defaultValue) }
        }
    }

    Column {
        options.forEach { option ->
            RadioButtonPreference(
                title = stringResource(option.titleId),
                summary = stringResource(option.summaryId),
                selected = selected == option.value,
                onClick = {
                    if (selected != option.value) {
                        selected = option.value
                        mSP?.put(key, option.value)
                    }
                },
            )
        }
    }
}
