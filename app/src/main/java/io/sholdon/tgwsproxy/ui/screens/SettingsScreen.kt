package io.sholdon.tgwsproxy.ui.screens

import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.sholdon.tgwsproxy.core.BatteryVendor
import io.sholdon.tgwsproxy.core.DeviceOem
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.core.SettingsDraft
import io.sholdon.tgwsproxy.ui.LocalStrings
import io.sholdon.tgwsproxy.ui.components.AppIconButton
import io.sholdon.tgwsproxy.ui.components.CardDivider
import io.sholdon.tgwsproxy.ui.components.ChoiceChip
import io.sholdon.tgwsproxy.ui.components.FieldLabel
import io.sholdon.tgwsproxy.ui.components.HintText
import io.sholdon.tgwsproxy.ui.components.ScreenHeader
import io.sholdon.tgwsproxy.ui.components.SectionHead
import io.sholdon.tgwsproxy.ui.components.TgButton
import io.sholdon.tgwsproxy.ui.components.TgButtonStyle
import io.sholdon.tgwsproxy.ui.components.TgCard
import io.sholdon.tgwsproxy.ui.components.TgSegmented
import io.sholdon.tgwsproxy.ui.components.ToggleRow
import io.sholdon.tgwsproxy.ui.components.ToneField

@Composable
fun SettingsScreen(
    draft: SettingsDraft,
    dirty: Boolean,
    errorMessage: String?,
    onDraftChange: (SettingsDraft) -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
    onRestart: () -> Unit,
) {
    val s = LocalStrings.current
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .imePadding(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 8.dp,
                bottom = navInset + 96.dp + if (dirty) 78.dp else 0.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "header") {
                ScreenHeader(
                    eyebrow = s.eyebrowSettings,
                    title = s.titleSettings,
                    action = {
                        AppIconButton(
                            icon = Icons.Rounded.RestartAlt,
                            contentDescription = s.restartDesc,
                            onClick = onRestart,
                        )
                    },
                )
            }
            if (errorMessage != null) {
                item(key = "error") {
                    ValidationBanner(errorMessage)
                }
            }
            item(key = "connection") {
                ConnectionCard(draft = draft, onChange = onDraftChange)
            }
            item(key = "routing") {
                RoutingCard(draft = draft, onChange = onDraftChange)
            }
            item(key = "cloudflare") {
                CloudflareCard(draft = draft, onChange = onDraftChange)
            }
            item(key = "appearance") {
                AppearanceCard(draft = draft, onChange = onDraftChange)
            }
            item(key = "advanced") {
                AdvancedCard(draft = draft, onChange = onDraftChange)
            }
        }

        AnimatedVisibility(
            visible = dirty,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, bottom = 88.dp),
            enter = slideInVertically(
                animationSpec = spring(dampingRatio = 0.85f, stiffness = 500f),
            ) { it / 2 } + fadeIn(animationSpec = tween(180)),
            exit = slideOutVertically(animationSpec = tween(150)) { it / 2 } + fadeOut(
                animationSpec = tween(120),
            ),
        ) {
            SaveBar(onReset = onReset, onSave = onSave)
        }
    }
}

@Composable
private fun ValidationBanner(message: String) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = cs.errorContainer,
        contentColor = cs.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Error,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = cs.error,
            )
            Spacer(Modifier.width(9.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onErrorContainer,
            )
        }
    }
}

@Composable
private fun SaveBar(onReset: () -> Unit, onSave: () -> Unit) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cs.surfaceContainerHigh,
        contentColor = cs.onSurface,
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TgButton(
                text = s.reset,
                onClick = onReset,
                style = TgButtonStyle.Tonal,
                modifier = Modifier.weight(1f),
                height = 44.dp,
                fontSize = 14.sp,
            )
            TgButton(
                text = s.save,
                onClick = onSave,
                style = TgButtonStyle.Primary,
                modifier = Modifier.weight(1.25f),
                height = 44.dp,
                fontSize = 14.sp,
            )
        }
    }
}

@Composable
private fun ConnectionCard(draft: SettingsDraft, onChange: (SettingsDraft) -> Unit) {
    val s = LocalStrings.current
    TgCard {
        SectionHead(icon = Icons.Rounded.Router, title = s.sectionConnection)
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            ToneField(
                value = draft.host,
                onValueChange = { onChange(draft.copy(host = it)) },
                label = s.fieldHost,
                modifier = Modifier.weight(1.25f),
            )
            ToneField(
                value = draft.port,
                onValueChange = { onChange(draft.copy(port = it)) },
                label = s.fieldPort,
                modifier = Modifier.weight(0.8f),
                keyboardType = KeyboardType.Number,
            )
        }
        Spacer(Modifier.height(9.dp))
        ToneField(
            value = draft.secret,
            onValueChange = { onChange(draft.copy(secret = it)) },
            label = s.fieldSecret,
            modifier = Modifier.fillMaxWidth(),
            monospace = true,
            keyboardType = KeyboardType.Ascii,
            trailingIcon = {
                AppIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = s.newSecretDesc,
                    onClick = { onChange(draft.copy(secret = ProxyConfig.randomSecret())) },
                    visualSize = 36.dp,
                    iconSize = 20.dp,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }
}

@Composable
private fun RoutingCard(draft: SettingsDraft, onChange: (SettingsDraft) -> Unit) {
    val s = LocalStrings.current
    TgCard {
        SectionHead(icon = Icons.Rounded.Route, title = s.sectionRouting)
        Spacer(Modifier.height(10.dp))
        ToggleRow(
            title = s.switchAutoRoute,
            description = s.switchAutoRouteDesc,
            checked = draft.autoRoute,
            onCheckedChange = { onChange(draft.copy(autoRoute = it)) },
        )
        Spacer(Modifier.height(10.dp))
        FieldLabel(if (draft.autoRoute) s.routeAutoLabel else s.routeLabel)
        Row(
            modifier = if (draft.autoRoute) Modifier else Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RouteChip("ws", s.routeWs, draft, onChange)
            RouteChip("cf", s.routeCf, draft, onChange)
            RouteChip("h2", s.routeH2, draft, onChange)
        }
        Spacer(Modifier.height(7.dp))
        Row(
            modifier = if (draft.autoRoute) Modifier else Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RouteChip("worker", s.routeWorker, draft, onChange)
            RouteChip("tcp", s.routeTcp, draft, onChange)
        }
        HintText(if (draft.autoRoute) s.hintAutoRoute else s.hintRoute)
        CardDivider()
        ToggleRow(
            title = s.switchCfFallback,
            description = s.switchCfFallbackDesc,
            checked = draft.cfproxy,
            onCheckedChange = { onChange(draft.copy(cfproxy = it)) },
        )
        CardDivider()
        ToggleRow(
            title = s.switchH2,
            description = s.switchH2Desc,
            checked = draft.h2,
            onCheckedChange = { onChange(draft.copy(h2 = it)) },
        )
        CardDivider()
        ToggleRow(
            title = s.switchNoSecure,
            description = s.switchNoSecureDesc,
            checked = draft.noSecure,
            onCheckedChange = { onChange(draft.copy(noSecure = it)) },
        )
        Spacer(Modifier.height(10.dp))
        FieldLabel(s.poolLabel)
        val poolSelected = draft.poolSize.trim().toIntOrNull() ?: -1
        TgSegmented(
            options = listOf(0, 2, 4, 6).map { it to it.toString() },
            selected = poolSelected,
            onSelect = { onChange(draft.copy(poolSize = it.toString())) },
        )
        Spacer(Modifier.height(14.dp))
        ToneField(
            value = draft.dcIpsText,
            onValueChange = { onChange(draft.copy(dcIpsText = it)) },
            label = s.fieldDcIps,
            modifier = Modifier.fillMaxWidth(),
            placeholder = s.placeholderDcIps,
            monospace = true,
            singleLine = false,
            minLines = 3,
            maxLines = 6,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Default,
        )
        HintText(s.hintDcIps)
    }
}

@Composable
private fun CloudflareCard(draft: SettingsDraft, onChange: (SettingsDraft) -> Unit) {
    val s = LocalStrings.current
    TgCard {
        SectionHead(icon = Icons.Rounded.Cloud, title = s.sectionCloudflare)
        Spacer(Modifier.height(14.dp))
        ToneField(
            value = draft.cfproxyUserDomains,
            onValueChange = { onChange(draft.copy(cfproxyUserDomains = it)) },
            label = s.fieldCfDomains,
            modifier = Modifier.fillMaxWidth(),
            placeholder = s.placeholderDomains,
            singleLine = false,
            minLines = 1,
            maxLines = 3,
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Default,
        )
        HintText(s.hintCfDomains)
        Spacer(Modifier.height(12.dp))
        ToneField(
            value = draft.cfproxyWorkerDomains,
            onValueChange = { onChange(draft.copy(cfproxyWorkerDomains = it)) },
            label = s.fieldWorkerDomains,
            modifier = Modifier.fillMaxWidth(),
            placeholder = s.placeholderDomains,
            singleLine = false,
            minLines = 1,
            maxLines = 3,
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Default,
        )
        HintText(s.hintWorkerDomains, icon = Icons.Rounded.Lightbulb)
    }
}

@Composable
private fun AppearanceCard(draft: SettingsDraft, onChange: (SettingsDraft) -> Unit) {
    val s = LocalStrings.current
    val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    TgCard {
        SectionHead(icon = Icons.Rounded.Palette, title = s.sectionAppearance)
        Spacer(Modifier.height(14.dp))
        FieldLabel(s.themeLabel)
        TgSegmented(
            options = listOf(
                "auto" to s.themeAuto,
                "light" to s.themeLight,
                "dark" to s.themeDark,
            ),
            selected = if (draft.appearance in setOf("auto", "light", "dark")) draft.appearance else "dark",
            onSelect = { onChange(draft.copy(appearance = it)) },
        )
        Spacer(Modifier.height(13.dp))
        ToggleRow(
            title = s.switchDynamicColor,
            description = if (dynamicSupported) s.switchDynamicColorDesc else s.switchDynamicColorDescUnsupported,
            checked = draft.dynamicColor,
            onCheckedChange = { onChange(draft.copy(dynamicColor = it)) },
            enabled = dynamicSupported,
        )
        CardDivider()
        FieldLabel(s.languageLabel)
        val activeLang = if (draft.language == "ru" || draft.language == "en") draft.language else s.code
        Row(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LanguageChip(
                label = s.langRu,
                selected = activeLang == "ru",
                onClick = { onChange(draft.copy(language = "ru")) },
            )
            LanguageChip(
                label = s.langEn,
                selected = activeLang == "en",
                onClick = { onChange(draft.copy(language = "en")) },
            )
        }
        CardDivider()
        ToggleRow(
            title = s.switchAutostart,
            description = null,
            checked = draft.autostart,
            onCheckedChange = { onChange(draft.copy(autostart = it)) },
        )
    }
}

@Composable
private fun LanguageChip(label: String, selected: Boolean, onClick: () -> Unit) {
    ChoiceChip(
        label = label,
        selected = selected,
        onClick = onClick,
        icon = if (selected) Icons.Rounded.Check else Icons.Rounded.Translate,
    )
}

@Composable
private fun AdvancedCard(draft: SettingsDraft, onChange: (SettingsDraft) -> Unit) {
    val s = LocalStrings.current
    val context = LocalContext.current
    TgCard {
        SectionHead(icon = Icons.Rounded.Tune, title = s.sectionAdvanced)
        Spacer(Modifier.height(14.dp))
        ToneField(
            value = draft.fakeTlsDomain,
            onValueChange = { onChange(draft.copy(fakeTlsDomain = it)) },
            label = s.fieldFakeTls,
            modifier = Modifier.fillMaxWidth(),
            placeholder = s.placeholderFakeTls,
            keyboardType = KeyboardType.Uri,
        )
        HintText(s.hintFakeTls)
        Spacer(Modifier.height(12.dp))
        ToggleRow(
            title = s.switchForceTestDc,
            description = s.switchForceTestDcDesc,
            checked = draft.forceTestDc,
            onCheckedChange = { onChange(draft.copy(forceTestDc = it)) },
        )
        CardDivider()
        ToggleRow(
            title = s.switchProxyProtocol,
            description = s.switchProxyProtocolDesc,
            checked = draft.proxyProtocol,
            onCheckedChange = { onChange(draft.copy(proxyProtocol = it)) },
        )
        CardDivider()
        ToggleRow(
            title = s.switchVerbose,
            description = s.switchVerboseDesc,
            checked = draft.verbose,
            onCheckedChange = { onChange(draft.copy(verbose = it)) },
        )
        CardDivider()
        ToggleRow(
            title = s.switchCheckUpdates,
            description = s.switchCheckUpdatesDesc,
            checked = draft.checkUpdates,
            onCheckedChange = { onChange(draft.copy(checkUpdates = it)) },
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            ToneField(
                value = draft.bufKb,
                onValueChange = { onChange(draft.copy(bufKb = it)) },
                label = s.fieldBufKb,
                modifier = Modifier.weight(0.85f),
                keyboardType = KeyboardType.Number,
            )
            ToneField(
                value = draft.logMaxMb,
                onValueChange = { onChange(draft.copy(logMaxMb = it)) },
                label = s.fieldLogMaxMb,
                modifier = Modifier.weight(1.15f),
                keyboardType = KeyboardType.Decimal,
            )
        }
        val batteryVendor = remember(context) { DeviceOem.batteryVendor(context) }
        if (batteryVendor != null) {
            BatteryOptimizationRow(batteryVendor)
        }
    }
}

@Composable
private fun RouteChip(
    value: String,
    label: String,
    draft: SettingsDraft,
    onChange: (SettingsDraft) -> Unit,
) {
    val auto = draft.autoRoute
    val selected = if (auto) value in draft.autoRoutes else draft.manualRoute == value
    ChoiceChip(
        label = label,
        selected = selected,
        multiSelect = auto,
        icon = if (auto && selected) Icons.Rounded.Check else null,
        onClick = {
            if (auto) {
                val current = draft.autoRoutes
                val next = if (selected) {
                    if (current.size <= 1) current else current - value
                } else {
                    current + value
                }
                onChange(
                    draft.copy(
                        autoRoutes = ProxyConfig.ROUTE_KEYS.filter { it in next },
                    )
                )
            } else {
                onChange(draft.copy(manualRoute = value))
            }
        },
    )
}

@Composable
private fun BatteryOptimizationRow(vendor: BatteryVendor) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val honor = vendor == BatteryVendor.HONOR || vendor == BatteryVendor.HUAWEI
    var ignoring by remember { mutableStateOf(isIgnoringBattery(context)) }
    var backgroundAllowed by remember { mutableStateOf(isBackgroundActivityAllowed(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoring = isIgnoringBattery(context)
                backgroundAllowed = isBackgroundActivityAllowed(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val allowed = !honor && ignoring && backgroundAllowed
    CardDivider()
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = s.batteryTitle,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.sp,
                ),
                color = cs.onSurface,
            )
            Text(
                text = if (honor) s.batteryDescHonor else s.batteryDesc,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        TgButton(
            text = when {
                allowed -> s.batteryGranted
                ignoring -> s.batteryConfigure
                else -> s.batteryGrant
            },
            onClick = {
                when {
                    !ignoring -> requestIgnoreBattery(context)
                    honor -> openAppLaunchSettings(context, vendor)
                    else -> openAppDetails(context)
                }
            },
            style = TgButtonStyle.Tonal,
            modifier = Modifier.width(116.dp),
            height = 44.dp,
            fontSize = 13.sp,
        )
    }
}

private fun isIgnoringBattery(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return try {
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Exception) {
        false
    }
}

private fun requestIgnoreBattery(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (_: Exception) {
        openAppDetails(context)
    }
}

private fun openAppDetails(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (_: Exception) {
    }
}

private fun openAppLaunchSettings(context: Context, vendor: BatteryVendor) {
    val components = when (vendor) {
        BatteryVendor.HONOR -> listOf(
            "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        )
        BatteryVendor.HUAWEI -> listOf(
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        )
        else -> emptyList()
    }
    for ((pkg, cls) in components) {
        try {
            context.startActivity(
                Intent()
                    .setClassName(pkg, cls)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        } catch (_: Exception) {
        }
    }
    openAppDetails(context)
}

private fun isBackgroundActivityAllowed(context: Context): Boolean {
    try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (Build.VERSION.SDK_INT >= 28 && am?.isBackgroundRestricted == true) return false
    } catch (_: Exception) {
    }
    try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return true
        for (op in listOf("android:run_any_in_background", "android:run_in_background")) {
            try {
                val mode = ops.checkOpNoThrow(op, Process.myUid(), context.packageName)
                if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED) return false
            } catch (_: Exception) {
            }
        }
    } catch (_: Exception) {
    }
    return true
}
