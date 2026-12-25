package io.github.yifeplayte.weboard.activity.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.yifeplayte.weboard.R

@Composable
fun refreshTexts(): List<String> = listOf(
    stringResource(R.string.refresh_pull),
    stringResource(R.string.refresh_release),
    stringResource(R.string.refresh_refreshing),
    stringResource(R.string.refresh_done),
)
