package io.sholdon.tgwsproxy.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.sholdon.tgwsproxy.R
import io.sholdon.tgwsproxy.core.DiagRow
import io.sholdon.tgwsproxy.core.Diagnostics
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.ui.LocalStrings
import io.sholdon.tgwsproxy.ui.components.AppIconButton
import io.sholdon.tgwsproxy.ui.components.ScreenHeader
import io.sholdon.tgwsproxy.ui.components.SectionBadge
import io.sholdon.tgwsproxy.ui.components.SectionHead
import io.sholdon.tgwsproxy.ui.components.TgButton
import io.sholdon.tgwsproxy.ui.components.TgButtonStyle
import io.sholdon.tgwsproxy.ui.components.TgCard
import io.sholdon.tgwsproxy.ui.components.rememberRichText
import io.sholdon.tgwsproxy.ui.fmt
import io.sholdon.tgwsproxy.ui.theme.TgColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.material.icons.rounded.Refresh
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.sholdon.tgwsproxy.BuildConfig
import io.sholdon.tgwsproxy.update.UpdateError
import io.sholdon.tgwsproxy.update.UpdateManager
import io.sholdon.tgwsproxy.update.UpdateState

private const val PREFS_UI = "tgws_ui_prefs"
private const val KEY_QUICK_START_SEEN = "quick_start_seen"
private const val SOURCE_URL = "https://github.com/Flowseal/tg-ws-proxy"

private enum class DiagKind { Cf, Worker }

private data class DiagResult(val rows: List<DiagRow>)

@Composable
fun AboutScreen(
    config: ProxyConfig,
    onBrowserFailed: () -> Unit,
) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val scope = rememberCoroutineScope()

    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
    }
    var quickStartExpanded by rememberSaveable {
        mutableStateOf(!prefs.getBoolean(KEY_QUICK_START_SEEN, false))
    }
    LaunchedEffect(Unit) {
        if (!prefs.getBoolean(KEY_QUICK_START_SEEN, false)) {
            prefs.edit().putBoolean(KEY_QUICK_START_SEEN, true).apply()
        }
    }

    var diagLoading by remember { mutableStateOf<DiagKind?>(null) }
    var diagResult by remember { mutableStateOf<DiagResult?>(null) }
    var diagError by remember { mutableStateOf<String?>(null) }

    fun openSource() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            onBrowserFailed()
        }
    }

    fun runDiag(kind: DiagKind) {
        if (diagLoading != null) return
        diagLoading = kind
        diagError = null
        scope.launch {
            try {
                val rows = when (kind) {
                    DiagKind.Cf -> Diagnostics.testCfProxy(config)
                    DiagKind.Worker -> Diagnostics.testCfWorker(config)
                }
                diagResult = DiagResult(rows)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagError = fmt(s.testFailed, e.message ?: e.javaClass.simpleName)
                diagResult = null
            } finally {
                diagLoading = null
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        ScreenHeader(
            eyebrow = s.eyebrowAbout,
            title = s.titleAbout,
            action = {
                AppIconButton(
                    icon = Icons.Rounded.Code,
                    contentDescription = s.sourceDesc,
                    onClick = { openSource() },
                )
            },
        )

        Column {
            BrandBlock()
            Spacer(Modifier.height(12.dp))
            TagRow()
        }

        QuickStartCard(
            expanded = quickStartExpanded,
            onToggle = { quickStartExpanded = !quickStartExpanded },
        )

        DiagnosticsCard(
            loading = diagLoading,
            result = diagResult,
            error = diagError,
            onTestCf = { runDiag(DiagKind.Cf) },
            onTestWorker = { runDiag(DiagKind.Worker) },
        )

        UpdateCard()

        TgCard(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
            Text(
                text = rememberRichText(s.license),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(navInset + 86.dp))
    }
}

@Composable
private fun UpdateCard() {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val state by UpdateManager.state.collectAsStateWithLifecycle()
    val errorText = when ((state as? UpdateState.Error)?.error) {
        UpdateError.NO_ASSET -> s.updateErrorNoAsset
        UpdateError.DOWNLOAD_FAILED -> s.updateErrorDownload
        UpdateError.HASH_MISMATCH -> s.updateErrorHash
        else -> s.updateErrorCheck
    }
    val statusText = when (val st = state) {
        UpdateState.Idle -> fmt(s.updateCurrentFmt, BuildConfig.VERSION_NAME)
        UpdateState.Checking -> s.updateChecking
        UpdateState.UpToDate -> s.updateUpToDate
        is UpdateState.Available -> fmt(s.updateAvailableFmt, st.version)
        is UpdateState.Downloading -> fmt(s.updateDownloadingFmt, st.progress)
        is UpdateState.Ready -> fmt(s.updateReadyFmt, st.version)
        is UpdateState.Error -> errorText
    }
    val statusColor = if (state is UpdateState.Error) cs.error else cs.onSurfaceVariant
    TgCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionBadge(icon = Icons.Rounded.Refresh, size = 36.dp, iconSize = 19.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = s.updateTitle,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(1.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                    ),
                    color = statusColor,
                    maxLines = 2,
                )
            }
            when (val st = state) {
                UpdateState.Checking -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                is UpdateState.Downloading -> Text(
                    text = "${st.progress}%",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = cs.onSurfaceVariant,
                )
                is UpdateState.Available -> AppIconButton(
                    icon = Icons.Rounded.Download,
                    contentDescription = s.updateDownload,
                    onClick = { UpdateManager.download(context, st) },
                    visualSize = 38.dp,
                    iconSize = 20.dp,
                )
                is UpdateState.Ready -> AppIconButton(
                    icon = Icons.Rounded.SystemUpdate,
                    contentDescription = s.updateInstall,
                    onClick = { UpdateManager.install(context) },
                    visualSize = 38.dp,
                    iconSize = 20.dp,
                )
                else -> AppIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = s.updateCheck,
                    onClick = { UpdateManager.check(context) },
                    visualSize = 38.dp,
                    iconSize = 20.dp,
                )
            }
        }
    }
}

@Composable
private fun BrandBlock() {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(68.dp)
                .shadow(
                    elevation = 8.dp,
                    shape = RoundedCornerShape(16.dp),
                    ambientColor = Color(0x22304080),
                    spotColor = Color(0x33304080),
                )
                .clip(RoundedCornerShape(16.dp))
                .background(cs.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_launcher_monochrome),
                contentDescription = null,
                colorFilter = ColorFilter.tint(cs.primary),
                modifier = Modifier
                    .fillMaxSize()
                    .scale(1.55f),
            )
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = "TG WS Proxy",
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 23.sp,
                    lineHeight = 27.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                ),
                color = cs.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = s.aboutSubtitle,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onSurfaceVariant,
            )
            Text(
                text = s.aboutUpstream,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagRow() {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(s.tagKotlin, s.tagCompose, s.tagM3, s.tagNoRoot).forEach { tag ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(cs.surfaceContainer)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text(
                    text = tag,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.1.sp,
                    ),
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun QuickStartCard(expanded: Boolean, onToggle: () -> Unit) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 600f),
        label = "quickStartChevron",
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cs.surfaceContainerLow,
        contentColor = cs.onSurface,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionBadge(
                    icon = Icons.Rounded.Bolt,
                    size = 36.dp,
                    corner = 13.dp,
                    iconSize = 20.dp,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = s.quickStartTitle,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.05).sp,
                        ),
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = s.quickStartSub,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            letterSpacing = 0.1.sp,
                        ),
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) s.detailsHide else s.detailsShow,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(chevronRotation),
                    tint = cs.onSurfaceVariant,
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 500f),
                ) + fadeIn(animationSpec = tween(220)),
                exit = shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.9f, stiffness = 600f),
                ) + fadeOut(animationSpec = tween(120)),
            ) {
                Column(
                    modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = cs.outlineVariant.copy(alpha = 0.55f),
                    )
                    StepItem(1, s.step1Title, s.step1Desc)
                    StepItem(2, s.step2Title, s.step2Desc)
                    StepItem(3, s.step3Title, s.step3Desc)
                }
            }
        }
    }
}

@Composable
private fun StepItem(number: Int, title: String, description: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(cs.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = cs.onPrimaryContainer,
            )
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.5.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.sp,
                ),
                color = cs.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = rememberRichText(description),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiagnosticsCard(
    loading: DiagKind?,
    result: DiagResult?,
    error: String?,
    onTestCf: () -> Unit,
    onTestWorker: () -> Unit,
) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    TgCard {
        SectionHead(icon = Icons.Rounded.NetworkCheck, title = s.checkTitle)
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TgButton(
                text = s.testCf,
                onClick = onTestCf,
                icon = Icons.Rounded.CloudDone,
                style = TgButtonStyle.Tonal,
                modifier = Modifier.weight(1f),
                height = 44.dp,
                fontSize = 13.5.sp,
                enabled = loading == null,
            )
            TgButton(
                text = s.testWorker,
                onClick = onTestWorker,
                icon = Icons.Rounded.Dns,
                style = TgButtonStyle.Outlined,
                modifier = Modifier.weight(1f),
                height = 44.dp,
                fontSize = 13.5.sp,
                enabled = loading == null,
            )
        }
        Spacer(Modifier.height(10.dp))
        when {
            loading != null -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = cs.primary,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = s.testing,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    ),
                    color = cs.onSurfaceVariant,
                )
            }
            !error.isNullOrBlank() -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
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
                    text = error,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    ),
                    color = cs.error,
                )
            }
            result != null -> Column(Modifier.fillMaxWidth()) {
                result.rows.forEachIndexed { index, row ->
                    if (index > 0) {
                        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                    }
                    DiagRowView(row)
                }
            }
            else -> Text(
                text = s.testIdle,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    letterSpacing = 0.1.sp,
                ),
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiagRowView(row: DiagRow) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val ext = TgColors.ext
    val tint = if (row.ok) ext.success else cs.error
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (row.ok) Icons.Rounded.CheckCircle else Icons.Rounded.Error,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = tint,
        )
        Spacer(Modifier.width(9.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
        ) {
            Text(
                text = row.label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = cs.onSurface,
            )
            if (row.detail.isNotBlank()) {
                Text(
                    text = row.detail,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        letterSpacing = 0.1.sp,
                    ),
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Text(
            text = if (row.ok) s.testOkShort else s.testFailShort,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
            ),
            color = tint,
            maxLines = 1,
            softWrap = false,
        )
    }
}
