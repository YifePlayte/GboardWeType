package com.yifeplayte.gboardwetype.activity.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.yifeplayte.gboardwetype.R

@Composable
fun refreshTexts(): List<String> = listOf(
    stringResource(R.string.refresh_pull),
    stringResource(R.string.refresh_release),
    stringResource(R.string.refresh_refreshing),
    stringResource(R.string.refresh_done),
)
