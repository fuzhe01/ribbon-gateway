package com.ribbon.gateway.ui.core

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.vector.ImageVector
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.ribbon.gateway.ui.compose.GlassBottomBar
import kotlinx.coroutines.launch

class WbTabItem(
    val icon: ImageVector,
    val label: String,
    val page: WbPage,
)

fun wbDefaultTabs(): List<WbTabItem> = listOf(
    WbTabItem(
        Icons.Filled.Home, "控制台",
        com.ribbon.gateway.ui.screen.console.ConsolePage(),
    ),
    WbTabItem(
        Icons.Filled.Person, "渠道",
        com.ribbon.gateway.ui.screen.channels.ChannelsPage(),
    ),
    WbTabItem(
        Icons.Filled.List, "模型",
        com.ribbon.gateway.ui.screen.console.ModelsPage(),
    ),
    WbTabItem(
        Icons.Filled.Info, "日志",
        com.ribbon.gateway.ui.screen.logs.LogsPage(),
    ),
    WbTabItem(
        Icons.Filled.Settings, "设置",
        com.ribbon.gateway.ui.screen.settings.MorePage(),
    ),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WbAppRoot(
    tabs: List<WbTabItem> = wbDefaultTabs(),
    darkTheme: Boolean = androidx.compose.foundation.isSystemInDarkTheme(),
    pagerState: PagerState = rememberPagerState(pageCount = { tabs.size }),
    wallpaper: (@Composable BoxScope.() -> Unit)? = null,
) {
    WbTheme(darkTheme = darkTheme) {
        WbAppScaffold(
            tabs = tabs,
            pagerState = pagerState,
            wallpaper = wallpaper,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WbAppScaffold(
    tabs: List<WbTabItem>,
    pagerState: PagerState,
    wallpaper: (@Composable BoxScope.() -> Unit)?,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val reduceMotion = WbTheme.reduceMotion
    val backdrop = rememberLayerBackdrop()
    val scope = rememberCoroutineScope()

    val pageSpec: AnimationSpec<Float> = if (reduceMotion) {
        snap()
    } else {
        spring(dampingRatio = PageSpringDamping, stiffness = PageSpringStiffness)
    }

    fun goTo(index: Int) {
        scope.launch {
            if (reduceMotion) {
                pagerState.scrollToPage(index)
            } else {
                pagerState.animateScrollToPage(index, animationSpec = pageSpec)
            }
        }
    }

    BackHandler(enabled = pagerState.currentPage != 0) {
        goTo(0)
    }

    val pageOffset = {
        pagerState.currentPage + pagerState.currentPageOffsetFraction
    }
    val scrolling = pagerState.isScrollInProgress
    val dragPress by animateFloatAsState(
        targetValue = if (scrolling) 1f else 0f,
        animationSpec = if (scrolling || reduceMotion) {
            snap()
        } else {
            spring(dampingRatio = BarPressDamping, stiffness = BarPressStiffness)
        },
        label = "wbBarPress",
    )

    WbToastHost {
        Box(Modifier.fillMaxSize()) {
            if (wallpaper != null) {
                wallpaper()
            } else {
                Box(Modifier.fillMaxSize().background(colors.bg))
            }

            Box(
                Modifier
                    .fillMaxSize()
                    .layerBackdrop(backdrop),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                ) { index ->
                    val tab = tabs.getOrNull(index) ?: return@HorizontalPager
                    Box(Modifier.fillMaxSize()) {
                        WbPageHost(
                            page = tab.page,
                            active = pagerState.currentPage == index,
                        )
                    }
                }
                }
            }

            GlassBottomBar(
                pageBackdrop = backdrop,
                items = tabs.map { it.icon to it.label },
                selectedIndex = pagerState.currentPage,
                pageOffset = pageOffset,
                press = { dragPress },
                onTap = { idx -> goTo(idx) },
                live = { scrolling },
                isDark = colors.isDark,
                accent = colors.accent,
                inactiveTint = colors.textTertiary,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = dimens.navFloatInset)
                    .padding(bottom = dimens.navFloatInset),
            )
        }
    }
}

@Composable
private fun rememberWallpaperBitmap(): ImageBitmap? {
    val resources = LocalResources.current
    val windowInfo = LocalWindowInfo.current
    val targetW = windowInfo.containerSize.width
    val targetH = windowInfo.containerSize.height

    return remember(targetW, targetH) {
        runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeResource(
                resources, com.ribbon.gateway.R.drawable.bg_hero, bounds)

            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0 && targetW > 0 && targetH > 0) {
                while (sample < MaxWallpaperSample &&
                        bounds.outWidth / (sample * 2) >= targetW &&
                        bounds.outHeight / (sample * 2) >= targetH) {
                    sample *= 2
                }
            }

            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            android.graphics.BitmapFactory.decodeResource(
                resources, com.ribbon.gateway.R.drawable.bg_hero, opts
            )?.asImageBitmap()
        }.getOrNull()
    }
}

@Composable
fun WbDefaultWallpaper(modifier: Modifier = Modifier, light: Boolean = false) {
    Box(modifier.fillMaxSize()) {
        if (light) {
            val lighten = ColorFilter.colorMatrix(
                ColorMatrix(
                    floatArrayOf(
                        0.32f, 0f, 0f, 0f, 168f,
                        0f, 0.32f, 0f, 0f, 168f,
                        0f, 0f, 0.32f, 0f, 168f,
                        0f, 0f, 0f, 1f, 0f,
                    )
                )
            )
            rememberWallpaperBitmap()?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    colorFilter = lighten,
                    modifier = Modifier.fillMaxSize(),
                )
            } ?: Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF0E1216)))
        } else {
            rememberWallpaperBitmap()?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } ?: Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF0E1216)))
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to androidx.compose.ui.graphics.Color.Transparent,
                            0.72f to androidx.compose.ui.graphics.Color.Transparent,
                            1f to androidx.compose.ui.graphics.Color(0x2E8FA8D0),
                        ),
                    ),
            )
        }
    }
}

private const val MaxWallpaperSample = 4096
private const val PageSpringDamping = 0.86f
private const val PageSpringStiffness = Spring.StiffnessMediumLow
private const val BarPressDamping = 0.9f
private const val BarPressStiffness = 3000f
