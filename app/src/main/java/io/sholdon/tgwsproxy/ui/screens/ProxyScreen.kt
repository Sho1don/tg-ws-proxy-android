package io.sholdon.tgwsproxy.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.togetherWith
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.South
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.sholdon.tgwsproxy.core.Constants
import io.sholdon.tgwsproxy.core.LogEntry
import io.sholdon.tgwsproxy.core.StatsSnapshot
import io.sholdon.tgwsproxy.service.ProxyRuntimeState
import io.sholdon.tgwsproxy.service.RunState
import io.sholdon.tgwsproxy.ui.LocalStrings
import io.sholdon.tgwsproxy.ui.components.AppIconButton
import io.sholdon.tgwsproxy.ui.components.LogLine
import io.sholdon.tgwsproxy.ui.components.ScreenHeader
import io.sholdon.tgwsproxy.ui.components.SectionHead
import io.sholdon.tgwsproxy.ui.components.TgButton
import io.sholdon.tgwsproxy.ui.components.TgButtonStyle
import io.sholdon.tgwsproxy.ui.components.TgCard
import io.sholdon.tgwsproxy.ui.fmt
import io.sholdon.tgwsproxy.ui.theme.TgColors
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun ProxyScreen(
    state: ProxyRuntimeState,
    logs: List<LogEntry>,
    onOpenSettings: () -> Unit,
    onToggle: () -> Unit,
    onOpenTelegram: () -> Unit,
    onCopyLink: () -> Unit,
    onAllLogs: () -> Unit,
) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val scroll = rememberScrollState()

    val runState = state.runState
    val running = runState == RunState.RUNNING
    val starting = runState == RunState.STARTING
    val stopping = runState == RunState.STOPPING
    val active = running || starting
    val config = state.config
    val stats = state.stats

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        ScreenHeader(
            eyebrow = s.eyebrowProxy,
            title = s.titleProxy,
            action = {
                AppIconButton(
                    icon = Icons.Rounded.Settings,
                    contentDescription = s.openSettingsDesc,
                    onClick = onOpenSettings,
                )
            },
        )

        HeroCard(state = state)

        if (runState == RunState.ERROR || !state.error.isNullOrBlank()) {
            ErrorCard(state)
        }

        Column(Modifier.fillMaxWidth()) {
            when {
                running -> {
                    TgButton(
                        text = s.openTelegram,
                        onClick = onOpenTelegram,
                        icon = Icons.AutoMirrored.Rounded.Send,
                        modifier = Modifier.fillMaxWidth(),
                        height = 52.dp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TgButton(
                            text = s.copyLink,
                            onClick = onCopyLink,
                            icon = Icons.Rounded.Link,
                            style = TgButtonStyle.Tonal,
                            modifier = Modifier.weight(1.25f),
                            height = 44.dp,
                            fontSize = 13.sp,
                        )
                        TgButton(
                            text = s.stopProxy,
                            onClick = onToggle,
                            icon = Icons.Rounded.PowerSettingsNew,
                            style = TgButtonStyle.Outlined,
                            modifier = Modifier.weight(0.95f),
                            height = 44.dp,
                            fontSize = 13.sp,
                        )
                    }
                }
                starting -> {
                    TgButton(
                        text = s.startingProxy,
                        onClick = {},
                        modifier = Modifier.fillMaxWidth(),
                        height = 52.dp,
                        enabled = false,
                    )
                }
                stopping -> {
                    TgButton(
                        text = s.stoppingProxy,
                        onClick = {},
                        modifier = Modifier.fillMaxWidth(),
                        height = 52.dp,
                        enabled = false,
                    )
                }
                else -> {
                    TgButton(
                        text = s.startProxy,
                        onClick = onToggle,
                        icon = Icons.Rounded.PowerSettingsNew,
                        modifier = Modifier.fillMaxWidth(),
                        height = 52.dp,
                    )
                }
            }
        }

        val (speedValue, speedUnit) = speedParts(state.downSpeed, s.speedUnitKb, s.speedUnitMb, s.speedUnitGb)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            MetricCard(
                modifier = Modifier.weight(1.05f),
                icon = Icons.Rounded.Devices,
                label = s.metricSessions,
                value = stats.active.toString(),
                unit = s.sessionNow,
                sub = fmt(s.totalFmt, stats.total),
            )
            MetricCard(
                modifier = Modifier.weight(1.10f),
                icon = Icons.Rounded.South,
                label = s.metricSpeed,
                value = speedValue,
                unit = speedUnit,
                sub = fmt(s.downFmt, Constants.humanBytes(stats.bytesDown)),
            )
            MetricCard(
                modifier = Modifier.weight(1.15f),
                icon = Icons.Rounded.Bolt,
                label = s.metricRoute,
                value = routeSummary(stats),
                unit = null,
                sub = fmt(s.routeSubFmt, stats.ws, stats.tcpFallback),
                accent = true,
            )
        }

        RoutesCard(stats = stats)

        JournalCard(logs = logs, onAllLogs = onAllLogs)

        Spacer(Modifier.height(navInset + 86.dp))
    }
}

private data class PillSpec(
    val label: String,
    val bg: Color,
    val fg: Color,
    val dot: Color,
    val ring: Color,
)

@Composable
private fun HeroCard(state: ProxyRuntimeState) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val ext = TgColors.ext
    val runState = state.runState


    val onHero = cs.onPrimaryContainer
    val activation by animateFloatAsState(
        targetValue = if (runState == RunState.RUNNING) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.45f, stiffness = 220f),
        label = "heroActivation",
    )
    val sweep = remember { Animatable(-1f) }
    val sweepScope = rememberCoroutineScope()
    var previousRunState by remember { mutableStateOf(runState) }
    LaunchedEffect(runState) {
        val previous = previousRunState
        previousRunState = runState
        if (runState == RunState.RUNNING) {
            sweepScope.launch {
                sweep.snapTo(0f)
                sweep.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing),
                )
                sweep.snapTo(-1f)
            }
        } else if (previous == RunState.RUNNING &&
            (runState == RunState.STOPPING || runState == RunState.STOPPED)
        ) {
            sweepScope.launch {
                sweep.snapTo(1f)
                sweep.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing),
                )
                sweep.snapTo(-1f)
            }
        }
    }
    val heroScale = 0.955f + 0.045f * activation
    val heroGlowScale = 0.88f + 0.12f * activation
    val heroGlowAlpha = 0.55f + 0.45f * activation

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = heroScale
                scaleY = heroScale
            }
            .clip(RoundedCornerShape(32.dp))
            .background(Brush.linearGradient(listOf(ext.heroStart, ext.heroEnd))),
    ) {

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 0.dp)
                .size(220.dp)
                .offset(x = 72.dp, y = (-104).dp)
                .graphicsLayer {
                    scaleX = heroGlowScale
                    scaleY = heroGlowScale
                    alpha = heroGlowAlpha
                }
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.20f), Color.Transparent),
                    ),
                ),
        )

        if (activation > 0.001f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = 0.10f * activation),
                                Color.Transparent,
                                ext.success.copy(alpha = 0.12f * activation),
                            )
                        )
                    ),
            )
        }

        Box(
            modifier = Modifier
                .matchParentSize()
                .drawBehind {
                    val progress = sweep.value
                    if (progress < 0f || progress > 1f) return@drawBehind
                    val edgeFade = minOf(
                        1f,
                        progress / 0.12f,
                        (1f - progress) / 0.22f,
                    ).coerceIn(0f, 1f)
                    if (edgeFade <= 0f) return@drawBehind
                    val band = size.width * 0.20f
                    val center = -band + progress * (size.width + band * 2f)
                    drawRect(
                        brush = Brush.linearGradient(
                            colorStops = arrayOf(
                                0f to Color.Transparent,
                                0.5f to Color.White.copy(alpha = 0.32f * edgeFade),
                                1f to Color.Transparent,
                            ),
                            start = Offset(center - band, 0f),
                            end = Offset(center + band, size.height),
                        )
                    )
                },
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(22.dp),
        ) {
            HeroStatusPill(runState = runState, cfEnabled = state.config.fallbackCfproxy)

            Spacer(Modifier.height(16.dp))
            AnimatedContent(
                targetState = runState,
                transitionSpec = {
                    (fadeIn(tween(260)) + slideInVertically(tween(260)) { it / 3 }) togetherWith
                        (fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 4 })
                },
                label = "heroText",
            ) { st ->
                val title = when (st) {
                    RunState.RUNNING -> s.heroRunning
                    RunState.STARTING -> s.heroStarting
                    RunState.STOPPING -> s.heroStopping
                    RunState.ERROR -> s.heroError
                    RunState.STOPPED -> s.heroStopped
                }
                val description = when (st) {
                    RunState.RUNNING -> s.heroDescRunning
                    RunState.STARTING -> s.heroDescStarting
                    RunState.STOPPING -> s.heroDescStopping
                    RunState.ERROR -> s.heroDescError
                    RunState.STOPPED -> s.heroDescStopped
                }
                Column {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontSize = 27.sp,
                            lineHeight = 32.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.5).sp,
                        ),
                        color = onHero,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = description,
                        modifier = Modifier.widthIn(max = 290.dp),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.5.sp,
                            lineHeight = 19.sp,
                            letterSpacing = 0.1.sp,
                        ),
                        color = onHero.copy(alpha = 0.82f),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(50))
                    .background(onHero.copy(alpha = 0.09f))
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Router,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = onHero.copy(alpha = 0.8f),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "${state.config.host} : ${state.config.port}",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.1.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = onHero,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HeroStatusPill(runState: RunState, cfEnabled: Boolean) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val ext = TgColors.ext
    val onHero = cs.onPrimaryContainer
    val transitioning = runState == RunState.STARTING || runState == RunState.STOPPING
    val pulse = if (transitioning) {
        val pulseTransition = rememberInfiniteTransition(label = "statusPulse")
        val animated by pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 620),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "statusPulseAlpha",
        )
        animated
    } else {
        1f
    }
    val pill = when (runState) {
        RunState.RUNNING -> PillSpec(
            label = if (cfEnabled) s.statusActiveCf else s.statusActiveWs,
            bg = ext.successContainer,
            fg = ext.onSuccessContainer,
            dot = ext.success,
            ring = ext.success.copy(alpha = 0.22f),
        )
        RunState.STARTING -> PillSpec(
            label = s.statusStarting,
            bg = onHero.copy(alpha = 0.10f),
            fg = onHero,
            dot = onHero.copy(alpha = 0.8f),
            ring = onHero.copy(alpha = 0.14f),
        )
        RunState.STOPPING -> PillSpec(
            label = s.statusStopping,
            bg = onHero.copy(alpha = 0.10f),
            fg = onHero,
            dot = onHero.copy(alpha = 0.8f),
            ring = onHero.copy(alpha = 0.14f),
        )
        RunState.ERROR -> PillSpec(
            label = s.statusError,
            bg = cs.errorContainer,
            fg = cs.onErrorContainer,
            dot = cs.error,
            ring = cs.error.copy(alpha = 0.22f),
        )
        RunState.STOPPED -> PillSpec(
            label = s.statusStopped,
            bg = onHero.copy(alpha = 0.10f),
            fg = onHero,
            dot = onHero.copy(alpha = 0.6f),
            ring = onHero.copy(alpha = 0.14f),
        )
    }
    val pillBg by animateColorAsState(
        targetValue = pill.bg,
        animationSpec = tween(320),
        label = "statusPillBg",
    )
    val pillFg by animateColorAsState(
        targetValue = pill.fg,
        animationSpec = tween(320),
        label = "statusPillFg",
    )
    val pillDot by animateColorAsState(
        targetValue = pill.dot,
        animationSpec = tween(320),
        label = "statusPillDot",
    )
    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(50))
            .background(pillBg)
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(pill.ring),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (transitioning) pillDot.copy(alpha = pillDot.alpha * pulse) else pillDot),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            text = pill.label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
            ),
            color = pillFg,
            maxLines = 1,
        )
    }
}

@Composable
private fun ErrorCard(state: ProxyRuntimeState) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = cs.errorContainer,
        contentColor = cs.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Rounded.Error,
                contentDescription = null,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp),
                tint = cs.error,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = s.errorCardTitle,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = cs.onErrorContainer,
                )
                val err = state.error
                if (!err.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            letterSpacing = 0.1.sp,
                        ),
                        color = cs.onErrorContainer.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricCard(
    icon: ImageVector,
    label: String,
    value: String,
    unit: String?,
    sub: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val bg = if (accent) cs.tertiaryContainer else cs.surfaceContainerLow
    val fg = if (accent) cs.onTertiaryContainer else cs.onSurface
    val secondary = if (accent) cs.onTertiaryContainer.copy(alpha = 0.72f) else cs.onSurfaceVariant
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .padding(start = 12.dp, end = 10.dp, top = 13.dp, bottom = 13.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = secondary,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = label.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.2.sp,
                    ),
                    color = secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!unit.isNullOrEmpty()) {
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = unit,
                        modifier = Modifier.padding(bottom = 2.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        color = secondary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 10.5.sp,
                    lineHeight = 14.sp,
                    letterSpacing = 0.1.sp,
                    fontFeatureSettings = "tnum",
                ),
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutesCard(stats: StatsSnapshot, modifier: Modifier = Modifier) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 700f),
        label = "routesChevron",
    )

    TgCard(modifier = modifier) {
        SectionHead(
            icon = Icons.Rounded.Route,
            title = s.routesTitle,
            trailing = {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(start = 8.dp, end = 8.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = cs.primary),
                ) {
                    Text(
                        text = if (expanded) s.detailsHide else s.detailsShow,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.sp,
                        ),
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(chevronRotation),
                        tint = cs.primary,
                    )
                }
            },
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            RouteChip(Icons.Rounded.SwapVert, s.chipWs, stats.ws)
            RouteChip(Icons.Rounded.Cloud, s.chipCf, stats.cfProxy)
            RouteChip(Icons.Rounded.Speed, s.chipH2, stats.h2)
            RouteChip(Icons.Rounded.Cable, s.chipTcp, stats.tcpFallback)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = spring(dampingRatio = 0.85f, stiffness = 500f),
            ) + fadeIn(animationSpec = tween(200)),
            exit = shrinkVertically(
                animationSpec = spring(dampingRatio = 0.9f, stiffness = 600f),
            ) + fadeOut(animationSpec = tween(120)),
        ) {
            Column(Modifier.padding(top = 12.dp)) {
                androidx.compose.material3.HorizontalDivider(
                    thickness = 1.dp,
                    color = cs.outlineVariant.copy(alpha = 0.55f),
                )
                Spacer(Modifier.height(6.dp))
                DetailRow(s.detailFronting, stats.fronting.toString())
                DetailRow(s.detailBad, stats.bad.toString())
                DetailRow(s.detailMasked, stats.masked.toString())
                DetailRow(s.detailPoolWs, "${stats.poolHits} / ${stats.poolMisses}")
                DetailRow(s.detailPoolCf, "${stats.cfPoolHits} / ${stats.cfPoolMisses}")
                DetailRow(s.detailH2, "${stats.h2Requests} / ${stats.h2Errors}")
                DetailRow(s.detailWsErrors, stats.wsErrors.toString())
                DetailRow(s.detailBytesUp, Constants.humanBytes(stats.bytesUp))
                DetailRow(s.detailBytesDown, Constants.humanBytes(stats.bytesDown))
            }
        }
    }
}

@Composable
private fun RouteChip(icon: ImageVector, label: String, count: Long) {
    val cs = MaterialTheme.colorScheme
    val lit = count > 0
    val bg by animateColorAsState(
        targetValue = if (lit) cs.primaryContainer else cs.surfaceContainer,
        animationSpec = tween(200),
        label = "routeChipBg",
    )
    val fg by animateColorAsState(
        targetValue = if (lit) cs.onPrimaryContainer else cs.onSurfaceVariant.copy(alpha = 0.62f),
        animationSpec = tween(200),
        label = "routeChipFg",
    )
    val textStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 12.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    )
    Row(
        modifier = Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(start = 9.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = fg,
        )
        Spacer(Modifier.width(5.dp))
        Text(text = label, style = textStyle, color = fg, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        Text(
            text = count.toString(),
            style = textStyle.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            color = fg.copy(alpha = 0.75f),
            maxLines = 1,
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.sp,
                lineHeight = 16.sp,
                letterSpacing = 0.1.sp,
            ),
            color = cs.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = cs.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun JournalCard(logs: List<LogEntry>, onAllLogs: () -> Unit) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val recent = remember(logs) { logs.takeLast(3).asReversed() }

    TgCard(contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 17.dp)) {
        SectionHead(
            icon = Icons.Rounded.Terminal,
            title = s.journalTitle,
            trailing = {
                TextButton(
                    onClick = onAllLogs,
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(start = 8.dp, end = 8.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = cs.primary),
                ) {
                    Text(
                        text = s.allLogs,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.sp,
                        ),
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = cs.primary,
                    )
                }
            },
        )
        Spacer(Modifier.height(9.dp))
        if (recent.isEmpty()) {
            Text(
                text = s.journalEmpty,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                ),
                color = cs.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                recent.forEach { entry ->
                    LogLine(
                        entry = entry,
                        fontSize = 11.sp,
                        lineHeight = 18.sp,
                        messageMaxLines = 1,
                        messageOverflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun speedParts(
    bytesPerSecond: Long,
    unitKb: String,
    unitMb: String,
    unitGb: String,
): Pair<String, String> {
    val v = bytesPerSecond.coerceAtLeast(0L)
    return when {
        v >= 1024L * 1024 * 1024 ->
            String.format(Locale.US, "%.1f", v / 1073741824.0) to unitGb
        v >= 1024L * 1024 ->
            String.format(Locale.US, "%.1f", v / 1048576.0) to unitMb
        else ->
            String.format(Locale.US, "%.1f", v / 1024.0) to unitKb
    }
}

private fun routeSummary(stats: StatsSnapshot): String {
    val parts = ArrayList<String>(2)
    if (stats.h2 > 0) parts.add("H2")
    if (stats.cfProxy > 0) parts.add("CF")
    return when {
        parts.isNotEmpty() -> parts.joinToString("+")
        stats.ws > 0 -> "WS"
        stats.tcpFallback > 0 -> "TCP"
        else -> "-"
    }
}
