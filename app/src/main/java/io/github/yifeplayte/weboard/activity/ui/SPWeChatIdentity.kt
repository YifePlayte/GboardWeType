package io.github.yifeplayte.weboard.activity.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.activity.pages.CloudPage
import io.github.yifeplayte.weboard.activity.pages.CloudRoute
import io.github.yifeplayte.weboard.activity.pages.LocalCloudNavigate
import io.github.yifeplayte.weboard.utils.IdentitySync
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.preference.ArrowPreference

/**
 * Entry points for the official WeType device group, common phrases and voice
 * personal dictionary. Linking a new device is always done on the dedicated
 * linked-devices page by entering a match code shown on another device.
 */
@Composable
fun SPWeChatIdentity(engineImported: Boolean = true) {
    val context = LocalContext.current
    val serviceReady = LocalServiceReady.current
    val navigateCloud = LocalCloudNavigate.current
    var paired by remember { mutableStateOf(false) }
    var identityJson by remember { mutableStateOf("") }

    LaunchedEffect(serviceReady) {
        if (!serviceReady) return@LaunchedEffect
        val raw = withContext(Dispatchers.IO) {
            runCatching { IdentitySync.sync(context) }.getOrElse {
                mSP?.getString("wechat_identity", "").orEmpty()
            }
        }
        identityJson = raw
        paired = raw.isNotBlank()
    }

    ArrowPreference(
        title = stringResource(R.string.device_group_page_title),
        summary = if (paired) {
            stringResource(R.string.wechat_identity_imported)
        } else {
            stringResource(R.string.wechat_identity_summary)
        },
        enabled = engineImported && serviceReady,
        onClick = {
            if (engineImported && serviceReady) navigateCloud(CloudRoute(CloudPage.DEVICE_GROUP, identityJson))
        },
    )
    ArrowPreference(
        title = stringResource(R.string.cross_device_sync_title),
        summary = stringResource(R.string.cross_device_sync_summary),
        enabled = engineImported && serviceReady,
        onClick = {
            if (engineImported && serviceReady) {
                navigateCloud(CloudRoute(CloudPage.CROSS_DEVICE_SYNC, identityJson))
            }
        },
    )
    ArrowPreference(
        title = stringResource(R.string.common_phrases_title),
        enabled = engineImported && serviceReady,
        onClick = {
            if (engineImported && serviceReady) navigateCloud(CloudRoute(CloudPage.COMMON_PHRASES))
        },
    )
    ArrowPreference(
        title = stringResource(R.string.personal_dict_title),
        enabled = engineImported && serviceReady,
        onClick = {
            if (engineImported && serviceReady) {
                if (identityJson.isBlank()) {
                    navigateCloud(CloudRoute(CloudPage.DEVICE_GROUP, ""))
                } else {
                    navigateCloud(CloudRoute(CloudPage.PERSONAL_DICTIONARY, identityJson))
                }
            }
        },
    )
    ArrowPreference(
        title = stringResource(R.string.sync_status_title),
        summary = stringResource(R.string.sync_status_summary),
        enabled = engineImported && serviceReady,
        onClick = {
            if (engineImported && serviceReady) {
                navigateCloud(CloudRoute(CloudPage.SYNC_STATUS, identityJson))
            }
        },
    )
}
