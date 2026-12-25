@file:OptIn(ExperimentalScrollBarApi::class)

package com.yifeplayte.gboardwetype.activity.pages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode as ComposeBlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yifeplayte.gboardwetype.BuildConfig
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.activity.ui.BlurredBar
import com.yifeplayte.gboardwetype.activity.ui.effect.BgEffectBackground
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardColors
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.VerticalScrollBar
import top.yukonga.miuix.kmp.basic.rememberScrollBarAdapter
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurBlendMode
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private const val SOURCE_URL = "https://github.com/YifePlayte/GboardWeType"
private const val ISSUES_URL = "https://github.com/YifePlayte/GboardWeType/issues"
private const val LICENSE_URL = "https://github.com/YifePlayte/GboardWeType/blob/main/LICENSE"
private const val AUTHOR_URL = "https://github.com/YifePlayte"
private const val MIUIX_URL = "https://github.com/compose-miuix-ui/miuix"
private const val DEXKIT_URL = "https://github.com/LuckyPray/DexKit"
private const val LIBXPOSED_URL = "https://github.com/libxposed/api"
private const val LIBSU_URL = "https://github.com/topjohnwu/libsu"
private const val EZHOOKTOOL_URL = "https://github.com/lingqiqi5211/EzHookTool"
private const val HIDDEN_API_BYPASS_URL = "https://github.com/LSPosed/AndroidHiddenApiBypass"
private const val ANDROIDX_URL = "https://github.com/androidx/androidx"
private const val KOTLIN_URL = "https://github.com/JetBrains/kotlin"

/**
 * About page following the miuix Example About layout: animated OS3 gradient
 * background, fixed hero logo that fades and shrinks as the list scrolls over
 * it, link cards, and a fading top bar.
 */
@Composable
fun AboutPage(
    onBack: () -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    val lazyListState = rememberLazyListState()
    val scrollProgress by remember(lazyListState) {
        derivedStateOf {
            when {
                lazyListState.firstVisibleItemIndex > 0 -> 1f
                else -> {
                    val spacer = lazyListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == "logoSpacer" }
                    if (spacer != null && spacer.size > 0) {
                        (lazyListState.firstVisibleItemScrollOffset.toFloat() / spacer.size)
                            .coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                }
            }
        }
    }
    val showTitle by remember {
        derivedStateOf { scrollProgress >= 0.45f }
    }
    val titleAlpha by animateFloatAsState(
        targetValue = if (showTitle) 1f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "aboutTitleAlpha",
    )
    val titleColor = MiuixTheme.colorScheme.onSurface.copy(alpha = titleAlpha)
    val collapsed = scrollProgress >= 1f
    val blurActive = backdrop != null && collapsed
    val barColor = when {
        blurActive -> Color.Transparent
        collapsed -> MiuixTheme.colorScheme.surface
        else -> Color.Transparent
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            BlurredBar(backdrop = backdrop, blurEnabled = blurActive) {
                SmallTopAppBar(
                    title = stringResource(R.string.about),
                    color = barColor,
                    titleColor = titleColor,
                    scrollBehavior = scrollBehavior,
                    navigationIcon = { BackNavigationIcon(onClick = onBack) },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = if (backdrop != null) {
                Modifier
                    .fillMaxSize()
                    .layerBackdrop(backdrop)
            } else {
                Modifier.fillMaxSize()
            },
        ) {
            val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                WindowInsets.captionBar.asPaddingValues().calculateBottomPadding()
            val scrollPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 8.dp,
                start = 12.dp,
                end = 12.dp,
                bottom = bottomInset + 12.dp,
            )
            val logoPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 40.dp,
            )
            AboutContent(
                scrollPadding = scrollPadding,
                logoPadding = logoPadding,
                scrollBehavior = scrollBehavior,
                lazyListState = lazyListState,
                scrollProgressProvider = { scrollProgress },
            )
        }
    }
}

@Composable
private fun AboutContent(
    scrollPadding: PaddingValues,
    logoPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    lazyListState: LazyListState,
    scrollProgressProvider: () -> Float,
) {
    val uriHandler = LocalUriHandler.current
    val titleBackdrop = rememberBlurBackdrop()
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val logoBlend = remember(isDark) {
        if (isDark) {
            listOf(
                BlendColorEntry(Color(0xe6a1a1a1), BlurBlendMode.ColorDodge),
                BlendColorEntry(Color(0x4de6e6e6), BlurBlendMode.LinearLight),
                BlendColorEntry(Color(0xff1af500), BlurBlendMode.Lab),
            )
        } else {
            listOf(
                BlendColorEntry(Color(0xcc4a4a4a), BlurBlendMode.ColorBurn),
                BlendColorEntry(Color(0xff4f4f4f), BlurBlendMode.LinearLight),
                BlendColorEntry(Color(0xff1af200), BlurBlendMode.Lab),
            )
        }
    }
    val cardColors = glassCardColors()
    val logoContentPadding = remember(logoPadding) {
        object : PaddingValues by logoPadding {
            override fun calculateTopPadding() = logoPadding.calculateTopPadding() + 52.dp
            override fun calculateBottomPadding() = 0.dp
        }
    }
    val logoHeightPx = remember { mutableIntStateOf(0) }

    BgEffectBackground(
        modifier = Modifier.fillMaxSize(),
        bgModifier = if (titleBackdrop != null) {
            Modifier.layerBackdrop(titleBackdrop)
        } else {
            Modifier
        },
        isFullSize = true,
        alpha = { 1f - scrollProgressProvider() },
    ) {
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(logoContentPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_about_monochrome_inverted),
                        contentDescription = null,
                        colorFilter = if (titleBackdrop == null) {
                            ColorFilter.tint(MiuixTheme.colorScheme.onBackground)
                        } else {
                            null
                        },
                        modifier = Modifier
                            .size(96.dp)
                            .graphicsLayer {
                                val progress = ((scrollProgressProvider() - 0.35f) / 0.15f)
                                    .coerceIn(0f, 1f)
                                alpha = 1f - progress
                                scaleX = 1f - progress * 0.05f
                                scaleY = 1f - progress * 0.05f
                            }
                            .then(
                                if (titleBackdrop != null) {
                                    Modifier.textureBlur(
                                        backdrop = titleBackdrop,
                                        shape = RoundedCornerShape(16.dp),
                                        blurRadius = 100f,
                                        noiseCoefficient = BlurDefaults.NoiseCoefficient,
                                        colors = BlurDefaults.blurColors(blendColors = logoBlend),
                                        contentBlendMode = ComposeBlendMode.DstIn,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                    )
                    Text(
                        text = stringResource(R.string.app_name),
                        modifier = Modifier
                            .padding(top = 12.dp, bottom = 5.dp)
                            .graphicsLayer {
                                val progress = ((scrollProgressProvider() - 0.20f) / 0.15f)
                                    .coerceIn(0f, 1f)
                                alpha = 1f - progress
                                scaleX = 1f - progress * 0.05f
                                scaleY = 1f - progress * 0.05f
                            }
                            .then(
                                if (titleBackdrop != null) {
                                    Modifier.textureBlur(
                                        backdrop = titleBackdrop,
                                        shape = RoundedCornerShape(16.dp),
                                        blurRadius = 100f,
                                        noiseCoefficient = BlurDefaults.NoiseCoefficient,
                                        colors = BlurDefaults.blurColors(blendColors = logoBlend),
                                        contentBlendMode = ComposeBlendMode.DstIn,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                        color = MiuixTheme.colorScheme.onBackground,
                        fontWeight = FontWeight.Bold,
                        fontSize = 35.sp,
                    )
                    Text(
                        text = stringResource(
                            R.string.about_version,
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                val progress = ((scrollProgressProvider() - 0.05f) / 0.15f)
                                    .coerceIn(0f, 1f)
                                alpha = 1f - progress
                                scaleX = 1f - progress * 0.05f
                                scaleY = 1f - progress * 0.05f
                            },
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = lazyListState,
                        modifier = Modifier.pageScrollModifiers(scrollBehavior),
                        contentPadding = scrollPadding,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item(key = "logoSpacer") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .layout { measurable, constraints ->
                                        val totalHeight = (
                                            logoHeightPx.intValue -
                                                scrollPadding.calculateTopPadding().roundToPx() +
                                                126.dp.roundToPx()
                                            ).coerceAtLeast(0)
                                        val placeable = measurable.measure(
                                            constraints.copy(
                                                minHeight = totalHeight,
                                                maxHeight = totalHeight,
                                            ),
                                        )
                                        layout(placeable.width, placeable.height) {
                                            placeable.place(0, 0)
                                        }
                                    },
                            )
                        }
                        item(key = "author") {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = cardColors,
                            ) {
                                LinkRow(
                                    title = stringResource(R.string.about_author),
                                    summary = "YifePlayte",
                                    trailing = "GitHub",
                                    onClick = { uriHandler.openUri(AUTHOR_URL) },
                                )
                            }
                        }
                        item(key = "links") {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = cardColors,
                                ) {
                                    LinkRow(
                                        title = stringResource(R.string.about_source),
                                        summary = stringResource(R.string.about_source_summary),
                                        trailing = "GitHub",
                                        onClick = { uriHandler.openUri(SOURCE_URL) },
                                    )
                                    LinkRow(
                                        title = stringResource(R.string.about_feedback),
                                        trailing = "GitHub",
                                        onClick = { uriHandler.openUri(ISSUES_URL) },
                                    )
                                }
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = cardColors,
                                ) {
                                    LinkRow(
                                        title = stringResource(R.string.about_license),
                                        trailing = "GPL-3.0",
                                        onClick = { uriHandler.openUri(LICENSE_URL) },
                                    )
                                }
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = cardColors,
                                ) {
                                    LinkRow(
                                        title = "Miuix",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(MIUIX_URL) },
                                    )
                                    LinkRow(
                                        title = "DexKit",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(DEXKIT_URL) },
                                    )
                                    LinkRow(
                                        title = "libxposed",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(LIBXPOSED_URL) },
                                    )
                                    LinkRow(
                                        title = "libsu",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(LIBSU_URL) },
                                    )
                                    LinkRow(
                                        title = "EzHookTool",
                                        trailing = "MIT",
                                        onClick = { uriHandler.openUri(EZHOOKTOOL_URL) },
                                    )
                                    LinkRow(
                                        title = "AndroidHiddenApiBypass",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(HIDDEN_API_BYPASS_URL) },
                                    )
                                    LinkRow(
                                        title = "AndroidX / Compose",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(ANDROIDX_URL) },
                                    )
                                    LinkRow(
                                        title = "Kotlin",
                                        trailing = "Apache-2.0",
                                        onClick = { uriHandler.openUri(KOTLIN_URL) },
                                    )
                                }
                            }
                        }
                        item(key = "copyright") {
                            Text(
                                text = stringResource(R.string.about_copyright),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp, bottom = 8.dp),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center,
                            )
                        }
                        item(key = "bottomSpacer") {
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                    VerticalScrollBar(
                        adapter = rememberScrollBarAdapter(lazyListState),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight(),
                        trackPadding = scrollPadding,
                    )
                }
            },
        ) { measurables, constraints ->
            val relaxed = constraints.copy(minWidth = 0, minHeight = 0)
            val logoPlaceable = measurables[0].measure(relaxed)
            if (logoHeightPx.intValue != logoPlaceable.height) {
                logoHeightPx.intValue = logoPlaceable.height
            }
            val listPlaceable = measurables[1].measure(relaxed)
            val width = constraints.constrainWidth(maxOf(logoPlaceable.width, listPlaceable.width))
            val height = constraints.constrainHeight(maxOf(logoPlaceable.height, listPlaceable.height))
            layout(width, height) {
                logoPlaceable.placeRelative(0, 0)
                listPlaceable.placeRelative(0, 0)
            }
        }
    }
}

private fun Modifier.pageScrollModifiers(scrollBehavior: ScrollBehavior): Modifier = this
    .overScrollVertical()
    .scrollEndHaptic()
    .nestedScroll(scrollBehavior.nestedScrollConnection)
    .fillMaxSize()

/**
 * Translucent card fill matching the miuix Example's GlassCard so the animated
 * background stays visible through the groups.
 */
@Composable
private fun glassCardColors(): CardColors {
    val scheme = MiuixTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val color = when {
        MiuixTheme.isDynamicColor -> if (isDark) {
            lerp(scheme.onSurfaceContainer, scheme.secondaryContainer, 0.30f).copy(alpha = 0.12f)
        } else {
            lerp(scheme.background, scheme.secondaryContainer, 0.32f).copy(alpha = 0.62f)
        }

        isDark -> scheme.onSurfaceContainer.copy(alpha = 0x14 / 255f)
        else -> scheme.surfaceContainer.copy(alpha = 0x8C / 255f)
    }
    return CardDefaults.defaultColors(color = color)
}

@Composable
private fun LinkRow(
    title: String,
    trailing: String,
    summary: String? = null,
    onClick: () -> Unit,
) {
    ArrowPreference(
        title = title,
        summary = summary,
        endActions = {
            Text(
                text = trailing,
                fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
        },
        onClick = onClick,
    )
}
