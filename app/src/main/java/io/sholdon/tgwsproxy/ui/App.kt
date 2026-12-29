package io.sholdon.tgwsproxy.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.sholdon.tgwsproxy.update.UpdateState
import io.sholdon.tgwsproxy.update.UpdateManager
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.core.SettingsDraft
import io.sholdon.tgwsproxy.core.SettingsValidationException
import io.sholdon.tgwsproxy.service.ProxyController
import io.sholdon.tgwsproxy.service.RunState
import io.sholdon.tgwsproxy.ui.components.copyToClipboard
import io.sholdon.tgwsproxy.ui.screens.AboutScreen
import io.sholdon.tgwsproxy.ui.screens.LogsScreen
import io.sholdon.tgwsproxy.ui.screens.ProxyScreen
import io.sholdon.tgwsproxy.ui.screens.SettingsScreen
import io.sholdon.tgwsproxy.ui.theme.TgWsTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class AppTab(
    val activeIcon: ImageVector,
    val inactiveIcon: ImageVector,
) {
    Proxy(Icons.Rounded.PowerSettingsNew, Icons.Outlined.PowerSettingsNew),
    Settings(Icons.Rounded.Tune, Icons.Outlined.Tune),
    Logs(Icons.Rounded.Terminal, Icons.Outlined.Terminal),
    Info(Icons.Rounded.Info, Icons.Outlined.Info),
}

private fun AppTab.label(s: Strings): String = when (this) {
    AppTab.Proxy -> s.tabProxy
    AppTab.Settings -> s.tabSettings
    AppTab.Logs -> s.tabLogs
    AppTab.Info -> s.tabInfo
}

@Composable
fun App() {
    val context = LocalContext.current
    val state by ProxyController.state.collectAsStateWithLifecycle()
    val logs by ProxyLogger.logs.collectAsStateWithLifecycle()
    val systemDark = isSystemInDarkTheme()

    val config = state.config
    val darkTheme = when (config.appearance) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val strings = remember(config.language) { stringsFor(config.language) }

    val view = LocalView.current
    DisposableEffect(darkTheme) {
        val window = view.context.findActivity()?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
        onDispose { }
    }

    TgWsTheme(darkTheme = darkTheme, dynamicColor = config.dynamicColor) {
        CompositionLocalProvider(LocalStrings provides strings) {
            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val pagerState = rememberPagerState(pageCount = { AppTab.entries.size })
            val tabIndex = pagerState.currentPage.coerceIn(0, AppTab.entries.lastIndex)
            val tab = AppTab.entries[tabIndex]
            val updateState by UpdateManager.state.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        UpdateManager.continuePendingInstall(context)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            LaunchedEffect(updateState) {
                if (updateState is UpdateState.Ready && UpdateManager.consumeAutoInstall()) {
                    UpdateManager.install(context)
                }
            }

            LaunchedEffect(Unit) {
                delay(1800)
                UpdateManager.maybeAutoCheck(context)
            }

            fun selectTab(target: AppTab) {
                scope.launch {
                    pagerState.animateScrollToPage(target.ordinal)
                }
            }

            val savedDraft = remember(config) { SettingsDraft.from(config) }
            var draft by remember(config) { mutableStateOf(savedDraft) }
            val dirty = draft != savedDraft
            var saveError by remember(config) { mutableStateOf<String?>(null) }

            fun showMessage(message: String) {
                scope.launch { snackbarHostState.showSnackbar(message) }
            }

            val notificationLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
            ) { _ ->

                ProxyController.start(context)
            }

            fun requestStart() {
                val needsPermission = Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                if (needsPermission) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ProxyController.start(context)
                }
            }

            fun toggleProxy() {
                when (state.runState) {
                    RunState.RUNNING, RunState.STARTING -> ProxyController.stop(context)
                    RunState.STOPPING -> Unit
                    else -> requestStart()
                }
            }

            fun openTelegram() {
                val link = ProxyController.linkFor(config)
                try {
                    val base = Intent(Intent.ACTION_VIEW, Uri.parse(link)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val pm = context.packageManager
                    val packages = pm.queryIntentActivities(base, PackageManager.MATCH_DEFAULT_ONLY)
                        .map { it.activityInfo.packageName }
                        .distinct()
                    if (packages.isEmpty()) throw IllegalStateException("Telegram not found")
                    val resolved = pm.resolveActivity(base, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
                    val defaultPackage = resolved?.takeUnless { isResolverActivity(it.name) }?.packageName
                    when {
                        defaultPackage != null -> context.startActivity(base.setPackage(defaultPackage))
                        packages.size == 1 -> context.startActivity(base.setPackage(packages.first()))
                        else -> context.startActivity(
                            Intent.createChooser(base, strings.openTelegram)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                } catch (_: Exception) {
                    copyToClipboard(context, "tg-ws-proxy", link)
                    showMessage(strings.openTelegramFailed)
                }
            }

            fun copyLink() {
                copyToClipboard(context, "tg-ws-proxy", ProxyController.linkFor(config))
                showMessage(strings.linkCopied)
            }

            fun restartRunning() {
                if (state.isRunning) {
                    ProxyController.restart(context)
                    showMessage(strings.restartingProxy)
                } else {
                    showMessage(strings.proxyNotRunning)
                }
            }

            fun saveSettings() {
                val validated = try {
                    draft.validate()
                } catch (e: SettingsValidationException) {
                    val message = validationMessage(strings, e)
                    saveError = message
                    showMessage(message)
                    return
                }
                saveError = null
                ProxyController.saveConfig(context, validated)

                draft = SettingsDraft.from(validated)
                showMessage(strings.saved)
            }

            var lastShownError by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(state.error) {
                val err = state.error
                if (!err.isNullOrBlank() && err != lastShownError) {
                    lastShownError = err
                    snackbarHostState.showSnackbar(err)
                } else if (err.isNullOrBlank()) {
                    lastShownError = null
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
            ) {

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                ) { page ->
                    when (AppTab.entries[page]) {
                        AppTab.Proxy -> ProxyScreen(
                            state = state,
                            logs = logs,
                            onOpenSettings = { selectTab(AppTab.Settings) },
                            onToggle = { toggleProxy() },
                            onOpenTelegram = { openTelegram() },
                            onCopyLink = { copyLink() },
                            onAllLogs = { selectTab(AppTab.Logs) },
                        )
                        AppTab.Settings -> SettingsScreen(
                            draft = draft,
                            dirty = dirty,
                            errorMessage = saveError,
                            onDraftChange = { updated ->
                                draft = updated
                                if (saveError != null) saveError = null
                            },
                            onReset = {
                                draft = savedDraft
                                saveError = null
                            },
                            onSave = { saveSettings() },
                            onRestart = { restartRunning() },
                        )
                        AppTab.Logs -> LogsScreen(
                            logs = logs,
                            onCopied = { showMessage(strings.logsCopied) },
                            onCleared = { showMessage(strings.logsCleared) },
                            onShareFailed = { showMessage(strings.shareNoApp) },
                            onNothingToCopy = { showMessage(strings.logsNothingToCopy) },
                        )
                        AppTab.Info -> AboutScreen(
                            config = config,
                            onBrowserFailed = { showMessage(strings.browserFailed) },
                        )
                    }
                }

                AppBottomNav(
                    pagerState = pagerState,
                    onSelect = { selectTab(it) },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )

                val settingsBarVisible = tab == AppTab.Settings && dirty
                val snackbarBottom = 92.dp + if (settingsBarVisible) 74.dp else 0.dp
                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(start = 16.dp, end = 16.dp, bottom = snackbarBottom),
                ) { data ->
                    Snackbar(
                        snackbarData = data,
                        shape = RoundedCornerShape(16.dp),
                        containerColor = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        actionColor = MaterialTheme.colorScheme.inversePrimary,
                    )
                }

                UpdateDialogs()

            }
        }
    }
}

@Composable
private fun UpdateDialogs() {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val state by UpdateManager.state.collectAsStateWithLifecycle()
    var dismissedVersion by remember { mutableStateOf<String?>(null) }
    when (val st = state) {
        is UpdateState.Available -> if (dismissedVersion != st.version) {
            AlertDialog(
                onDismissRequest = { dismissedVersion = st.version },
                icon = {
                    Icon(
                        imageVector = Icons.Rounded.SystemUpdate,
                        contentDescription = null,
                    )
                },
                title = { Text(s.updateDialogTitle) },
                text = { Text(fmt(s.updateAvailableFmt, st.version)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dismissedVersion = st.version
                            UpdateManager.download(context, st)
                        },
                    ) {
                        Text(s.updateDownload)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { dismissedVersion = st.version }) {
                        Text(s.updateLater)
                    }
                },
                shape = RoundedCornerShape(28.dp),
                containerColor = cs.surfaceContainerHigh,
            )
        }
        is UpdateState.Downloading -> AlertDialog(
            onDismissRequest = {},
            icon = {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                )
            },
            title = { Text(s.updateDownloadingTitle) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(fmt(s.updateDownloadingFmt, st.progress))
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { st.progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {},
            shape = RoundedCornerShape(28.dp),
            containerColor = cs.surfaceContainerHigh,
        )
        else -> Unit
    }
}

@Composable
private fun AppBottomNav(
    pagerState: PagerState,
    onSelect: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val lastIndex = AppTab.entries.lastIndex
    val selected = AppTab.entries[pagerState.currentPage.coerceIn(0, lastIndex)]
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(68.dp),
            shape = RoundedCornerShape(32.dp),
            color = cs.surfaceContainerHigh,
            contentColor = cs.onSurface,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.65f)),
            shadowElevation = 12.dp,
            tonalElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(7.dp)
                    .selectableGroup(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AppTab.entries.forEach { tab ->
                    NavItem(
                        tab = tab,
                        label = tab.label(strings),
                        selected = tab == selected,
                        onClick = { onSelect(tab) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RowScope.NavItem(
    tab: AppTab,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val fg by animateColorAsState(
        targetValue = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant,
        animationSpec = tween(200),
        label = "navItemFg",
    )

    val weight by animateFloatAsState(
        targetValue = if (selected) 1.9f else 1f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
        label = "navItemWeight",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 900f),
        label = "navItemPressScale",
    )
    Box(
        modifier = Modifier
            .weight(weight)
            .height(52.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(RoundedCornerShape(26.dp))
            .background(if (selected) cs.primaryContainer else Color.Transparent)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                role = Role.Tab,
            ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = selected,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                fadeIn(animationSpec = tween(180)) togetherWith fadeOut(animationSpec = tween(90))
            },
            contentAlignment = Alignment.Center,
            label = "navItemContent",
        ) { active ->
            if (active) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = tab.activeIcon,
                        contentDescription = null,
                        modifier = Modifier.size(21.dp),
                        tint = fg,
                    )
                    Spacer(Modifier.width(6.dp))
                    NavLabel(text = label, color = fg, size = 13.sp, weight = FontWeight.SemiBold)
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = tab.inactiveIcon,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = fg,
                    )
                    Spacer(Modifier.height(1.dp))
                    NavLabel(text = label, color = fg, size = 10.sp, weight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
private fun NavLabel(text: String, color: Color, size: TextUnit, weight: FontWeight) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.copy(
            fontSize = size,
            lineHeight = (size.value * 1.2f).sp,
            fontWeight = weight,
            letterSpacing = 0.sp,
        ),
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun validationMessage(s: Strings, e: SettingsValidationException): String = when (e.key) {
    "bad_host" -> s.errBadHost
    "bad_port" -> s.errBadPort
    "dc_format" -> fmt(s.errDcFormat, e.entry ?: "")
    "dc_invalid" -> fmt(s.errDcInvalid, e.entry ?: "")
    "bad_secret_len" -> s.errSecretLen
    "bad_secret_hex" -> s.errSecretHex
    else -> s.errUnknown
}

private fun isResolverActivity(name: String): Boolean =
    name.contains("Resolver", ignoreCase = true)

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
