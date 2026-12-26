package io.sholdon.tgwsproxy.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.sholdon.tgwsproxy.core.LogEntry
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.ui.LocalStrings
import io.sholdon.tgwsproxy.ui.components.AppIconButton
import io.sholdon.tgwsproxy.ui.components.ChoiceChip
import io.sholdon.tgwsproxy.ui.components.LogLine
import io.sholdon.tgwsproxy.ui.components.ScreenHeader
import io.sholdon.tgwsproxy.ui.components.copyToClipboard
import io.sholdon.tgwsproxy.ui.components.levelTag
import kotlin.math.abs

private enum class LogFilter { All, Errors, Debug }

@Composable
fun LogsScreen(
    logs: List<LogEntry>,
    onCopied: () -> Unit,
    onCleared: () -> Unit,
    onShareFailed: () -> Unit,
    onNothingToCopy: () -> Unit,
) {
    val s = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var filterName by rememberSaveable { mutableStateOf(LogFilter.All.name) }
    val filter = remember(filterName) { LogFilter.valueOf(filterName) }
    var confirmClear by remember { mutableStateOf(false) }

    val filtered = remember(logs, filter) {
        when (filter) {
            LogFilter.All -> logs
            LogFilter.Errors -> logs.filter { it.level == "W" || it.level == "E" }
            LogFilter.Debug -> logs.filter { it.level == "D" }
        }
    }

    val listState = rememberLazyListState()
    val lastSeq = filtered.lastOrNull()?.seq
    LaunchedEffect(filtered.size, filter, lastSeq) {
        if (filtered.isNotEmpty()) {
            val lastIndex = filtered.lastIndex
            if (abs(lastIndex - listState.firstVisibleItemIndex) > 30) {
                listState.scrollToItem(lastIndex)
            } else {
                listState.animateScrollToItem(lastIndex)
            }
        }
    }

    fun exportText(): String =
        filtered.joinToString("\n") { "${it.time} [${it.levelTag()}] ${it.message}" }

    fun copyLogs() {
        if (filtered.isEmpty()) {
            onNothingToCopy()
            return
        }
        if (copyToClipboard(context, "tgws-logs", exportText())) onCopied() else onNothingToCopy()
    }

    fun shareLogs() {
        if (filtered.isEmpty()) {
            onNothingToCopy()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, s.shareLogsTitle)
            putExtra(Intent.EXTRA_TEXT, exportText())
        }
        try {
            context.startActivity(Intent.createChooser(send, s.shareLogsTitle))
        } catch (_: Exception) {
            onShareFailed()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        ScreenHeader(
            eyebrow = s.eyebrowLogs,
            title = s.titleLogs,
            action = {
                AppIconButton(
                    icon = Icons.Rounded.DeleteSweep,
                    contentDescription = s.clearLogsDesc,
                    onClick = { confirmClear = true },
                )
            },
        )
        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChoiceChip(
                    label = s.filterAll,
                    selected = filter == LogFilter.All,
                    onClick = { filterName = LogFilter.All.name },
                )
                ChoiceChip(
                    label = s.filterErrors,
                    selected = filter == LogFilter.Errors,
                    onClick = { filterName = LogFilter.Errors.name },
                )
                ChoiceChip(
                    label = s.filterDebug,
                    selected = filter == LogFilter.Debug,
                    onClick = { filterName = LogFilter.Debug.name },
                )
            }
            AppIconButton(
                icon = Icons.Rounded.ContentCopy,
                contentDescription = s.copyLogsDesc,
                onClick = { copyLogs() },
                visualSize = 40.dp,
                iconSize = 20.dp,
            )
            Spacer(Modifier.width(4.dp))
            AppIconButton(
                icon = Icons.Rounded.IosShare,
                contentDescription = s.shareLogsDesc,
                onClick = { shareLogs() },
                visualSize = 40.dp,
                iconSize = 20.dp,
            )
        }

        Spacer(Modifier.height(12.dp))
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(bottom = navInset + 86.dp),
            shape = RoundedCornerShape(28.dp),
            color = cs.surfaceContainerLow,
            contentColor = cs.onSurface,
        ) {
            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        modifier = Modifier.size(30.dp),
                        tint = cs.outline,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (logs.isEmpty()) s.logsEmpty else s.logsEmptyFiltered,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 13.5.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.sp,
                        ),
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 15.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    items(items = filtered, key = { it.seq }) { entry ->
                        LogLine(
                            entry = entry,
                            fontSize = 11.sp,
                            lineHeight = 18.5.sp,
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DeleteSweep,
                    contentDescription = null,
                )
            },
            title = { Text(s.clearLogsTitle) },
            text = { Text(s.clearLogsMessage) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        ProxyLogger.clear()
                        onCleared()
                    },
                ) {
                    Text(text = s.clearAction, color = cs.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(s.cancel)
                }
            },
            shape = RoundedCornerShape(28.dp),
            containerColor = cs.surfaceContainerHigh,
        )
    }
}
