package com.yifeplayte.gboardwetype.activity.pages

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import com.yifeplayte.gboardwetype.activity.ui.rememberServiceReady
import com.yifeplayte.gboardwetype.engine.EngineImport
import com.yifeplayte.gboardwetype.engine.GuestPayloadResult
import com.yifeplayte.gboardwetype.engine.RuntimeIssue
import com.yifeplayte.gboardwetype.utils.IdentitySync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

enum class CloudPage {
    DEVICE_GROUP,
    CROSS_DEVICE_SYNC,
    COMMON_PHRASES,
    PERSONAL_DICTIONARY,
    SYNC_STATUS,
    PLUS_SETTINGS,
    AUX_INPUT,
    ENGINE,
    FUZZY_PINYIN,
    ABOUT,
}

data object HomeRoute : NavKey

data class CloudRoute(val page: CloudPage, val identityJson: String = "") : NavKey

val LocalCloudNavigate = compositionLocalOf<(CloudRoute) -> Unit> { {} }

@Composable
fun Main() {
    MiuixTheme(
        colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    ) {
        val context = LocalContext.current
        val view = LocalView.current
        val focusManager = LocalFocusManager.current
        val inputMethodManager = remember(context) {
            context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        }
        val leaveCurrentPage = {
            focusManager.clearFocus()
            inputMethodManager?.hideSoftInputFromWindow(view.windowToken, 0)
        }
        val engineImported = remember { mutableStateOf(EngineImport.readMeta(context) != null) }
        val serviceReady = rememberServiceReady()
        var startupIssues by remember { mutableStateOf<List<RuntimeIssue>>(emptyList()) }
        LaunchedEffect(serviceReady, engineImported.value) {
            if (!serviceReady) {
                startupIssues = emptyList()
                return@LaunchedEffect
            }
            startupIssues = withContext(Dispatchers.IO) {
                val issues = ArrayList<RuntimeIssue>()
                runCatching { IdentitySync.sync() }.onFailure {
                    issues.add(RuntimeIssue("identity", it.message ?: it.javaClass.simpleName))
                }
                IdentitySync.lastError.takeIf { it.isNotBlank() }?.let { message ->
                    if (issues.none { it.source == "identity" && it.message == message }) {
                        issues.add(RuntimeIssue("identity", message))
                    }
                }
                if (engineImported.value) {
                    val result = runCatching { EngineImport.ensureGuestPayload(context) }
                        .getOrElse {
                            GuestPayloadResult.Failed(it.message ?: it.javaClass.simpleName)
                        }
                    if (result is GuestPayloadResult.Failed) {
                        issues.add(RuntimeIssue("import", result.message))
                    }
                }
                issues.toList()
            }
        }
        val backStack = remember { navBackStackOf(HomeRoute) }
        val navigate: (CloudRoute) -> Unit = { route ->
            if (route !in backStack) {
                leaveCurrentPage()
                backStack.add(route)
            }
        }
        val pop: () -> Unit = {
            if (backStack.size > 1) {
                leaveCurrentPage()
                backStack.removeLastOrNull()
            }
        }
        CompositionLocalProvider(LocalCloudNavigate provides navigate) {
            NavDisplay(
                backStack = backStack,
                onBack = pop,
                effects = NavDisplayEffects(
                    cornerClipRadius = rememberNavSystemCornerRadius(),
                ),
            ) {
                entry<HomeRoute> {
                    HomePage(
                        engineImported = engineImported.value,
                        startupIssues = startupIssues,
                    )
                }
                entry<CloudRoute> { route ->
                    when (route.page) {
                        CloudPage.DEVICE_GROUP -> DeviceGroupPage(
                            identityJson = route.identityJson,
                            onBack = pop,
                        )
                        CloudPage.CROSS_DEVICE_SYNC -> CrossDeviceSyncPage(
                            identityJson = route.identityJson,
                            onBack = pop,
                        )
                        CloudPage.COMMON_PHRASES -> CommonPhrasesPage(
                            onBack = pop,
                        )
                        CloudPage.PERSONAL_DICTIONARY -> PersonalDictionaryPage(
                            identityJson = route.identityJson,
                            onBack = pop,
                        )
                        CloudPage.SYNC_STATUS -> SyncStatusPage(
                            identityJson = route.identityJson,
                            onBack = pop,
                        )
                        CloudPage.PLUS_SETTINGS -> PlusSettingsPage(onBack = pop)
                        CloudPage.AUX_INPUT -> AuxInputPage(onBack = pop)
                        CloudPage.ENGINE -> EnginePage(
                            onBack = pop,
                            onImportedChanged = { engineImported.value = it },
                        )
                        CloudPage.FUZZY_PINYIN -> FuzzyPinyinPage(onBack = pop)
                        CloudPage.ABOUT -> AboutPage(onBack = pop)
                    }
                }
            }
        }
    }
}
