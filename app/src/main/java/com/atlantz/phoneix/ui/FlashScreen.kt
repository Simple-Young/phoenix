package com.atlantz.phoneix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.atlantz.phoneix.R
import com.atlantz.phoneix.flash.FlashController
import com.atlantz.phoneix.flash.FlashSession
import com.atlantz.phoneix.flash.LogLevel
import com.atlantz.phoneix.flash.Stage
import kotlinx.coroutines.delay

/** 烧录页：阶段列表、总进度、速度、日志，可取消 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlashScreen(state: FlashController.State, onCancel: () -> Unit) {
    var confirmCancel by remember { mutableStateOf(false) }
    BackHandler { confirmCancel = true }

    // 还没连上设备就取消：什么都没写，不用吓人
    val deviceTouched = Stage.CONNECT_DEVICE in state.completed
    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text(stringResource(R.string.flash_cancel_title)) },
            text = {
                Text(stringResource(if (deviceTouched) R.string.flash_cancel_text else R.string.flash_cancel_text_early))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmCancel = false
                        onCancel()
                    },
                ) { Text(stringResource(R.string.flash_cancel_yes), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text(stringResource(R.string.flash_keep_going)) } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.flash_title)) },
                actions = {
                    TextButton(onClick = { confirmCancel = true }) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = state.current?.let { stageName(it) } ?: stringResource(R.string.flash_preparing),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    when {
                        state.current == Stage.CONNECT_DEVICE -> WaitingDetail(state.currentSince)
                        state.partitionName != null -> PartitionDetail(state)
                    }
                }
                // 等设备接入时没有进度可言
                if (state.current != Stage.CONNECT_DEVICE) {
                    Text(
                        text = "${state.overallPercent.toInt()}%",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (state.current == Stage.CONNECT_DEVICE) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp),
                )
            } else {
                LinearProgressIndicator(
                    progress = { state.overallPercent / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp),
                )
            }

            if (state.current == Stage.CONNECT_DEVICE) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.flash_wait_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            if (state.stages.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        for (stage in state.stages) {
                            StageRow(
                                stage = stage,
                                done = stage in state.completed,
                                current = stage == state.current,
                            )
                        }
                    }
                }
            }

            Text(stringResource(R.string.flash_log), style = MaterialTheme.typography.titleSmall)
            LogView(state.log)
        }
    }
}

/** 分区名、已写入量和速度 */
@Composable
private fun PartitionDetail(state: FlashController.State) {
    val name = state.partitionName ?: return
    val total = state.stageTotal
    val detail = buildString {
        append(stringResource(R.string.flash_partition, name, state.partitionIndex, state.partitionTotal))
        if (total > 0) append(" · ").append(formatBytes(state.stageProgress)).append(" / ").append(formatBytes(total))
        if (state.bytesPerSecond > 0) append(" · ").append(formatSpeed(state.bytesPerSecond))
    }
    Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 等待设备接入时显示离超时还剩多久 */
@Composable
private fun WaitingDetail(startedAt: Long) {
    var remaining by remember { mutableLongStateOf(FlashSession.DEVICE_WAIT_MAX_MS) }
    LaunchedEffect(startedAt) {
        while (true) {
            remaining = startedAt + FlashSession.DEVICE_WAIT_MAX_MS - System.currentTimeMillis()
            delay(1_000)
        }
    }
    Text(
        text = stringResource(R.string.flash_waiting, formatDuration(remaining)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun StageRow(stage: Stage, done: Boolean, current: Boolean) {
    val color = when {
        done -> MaterialTheme.colorScheme.primary
        current -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (current) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        } else if (done) {
            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
        } else {
            Icon(Icons.Default.RadioButtonUnchecked, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = stageName(stage),
            style = MaterialTheme.typography.bodyMedium,
            color = if (done || current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
internal fun LogView(log: List<FlashController.LogLine>) {
    val listState = rememberLazyListState()
    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) listState.scrollToItem(log.size - 1)
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 240.dp, max = 420.dp),
    ) {
        LazyColumn(state = listState, modifier = Modifier.padding(8.dp)) {
            items(log) { line ->
                Text(
                    text = "${formatTime(line.millis)} ${line.message}",
                    color = logColor(line.level),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}

@Composable
private fun logColor(level: LogLevel): Color = when (level) {
    LogLevel.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
    LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
    LogLevel.SUCCESS -> Color(0xFF2E7D32)
    LogLevel.WARN -> Color(0xFF9A6B00)
    LogLevel.ERROR -> MaterialTheme.colorScheme.error
}

@Composable
internal fun stageName(stage: Stage): String = stringResource(
    when (stage) {
        Stage.INIT -> R.string.stage_init
        Stage.CONNECT_DEVICE -> R.string.stage_connect_device
        Stage.FEL_DRAM -> R.string.stage_fel_dram
        Stage.FEL_UBOOT -> R.string.stage_fel_uboot
        Stage.FEL_RECONNECT -> R.string.stage_fel_reconnect
        Stage.FES_QUERY -> R.string.stage_fes_query
        Stage.FES_ERASE -> R.string.stage_fes_erase
        Stage.FES_MBR -> R.string.stage_fes_mbr
        Stage.FES_PARTITIONS -> R.string.stage_fes_partitions
        Stage.FES_BOOT -> R.string.stage_fes_boot
        Stage.FES_MODE -> R.string.stage_fes_mode
    },
)

/** 三个页面之间的切换 */
@Composable
internal fun <T> PageCrossfade(target: T, content: @Composable (T) -> Unit) {
    Crossfade(targetState = target, label = "page") { content(it) }
}

@Composable
internal fun CenteredMessage(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ErrorIcon(modifier: Modifier = Modifier) {
    Icon(Icons.Default.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = modifier.size(20.dp))
}
