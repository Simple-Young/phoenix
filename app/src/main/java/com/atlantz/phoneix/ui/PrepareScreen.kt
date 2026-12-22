package com.atlantz.phoneix.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.atlantz.phoneix.R
import com.atlantz.phoneix.flash.FlashMode
import com.atlantz.phoneix.flash.FirmwareOverview
import com.atlantz.phoneix.flash.PostAction
import com.atlantz.phoneix.ui.MainViewModel.Check

/** 准备页：选固件 → 看分区表 → 选模式和选项 → 确认设备 → 开始 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PrepareScreen(viewModel: MainViewModel, onStart: () -> Unit) {
    val firmware by viewModel.firmware.collectAsStateWithLifecycle()
    val firmwareError by viewModel.firmwareError.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    val verify by viewModel.verify.collectAsStateWithLifecycle()
    val postAction by viewModel.postAction.collectAsStateWithLifecycle()
    val check by viewModel.check.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()

    // 底部栏只认 Compose 状态：直接读 viewModel.canStart（普通属性）的话，检查完成后按钮不会刷新
    val canStart = firmware != null && check is Check.Ok

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::loadFirmware)
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
        bottomBar = {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.start))
                }
                if (!canStart) {
                    Text(
                        text = stringResource(R.string.start_blocked),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ---- 固件
            SectionCard(title = stringResource(R.string.section_firmware)) {
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.firmware_loading))
                    }

                    firmware != null -> FirmwareInfo(firmware!!, onPick = { picker.launch(arrayOf("*/*")) })

                    else -> {
                        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.firmware_pick))
                        }
                        Hint(stringResource(R.string.firmware_hint))
                        firmwareError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }

            firmware?.let { fw ->
                // ---- 分区
                SectionCard(title = stringResource(R.string.section_partitions, fw.overview.partitions.size)) {
                    for (partition in fw.overview.partitions) {
                        PartitionRow(
                            partition = partition,
                            selectable = mode == FlashMode.PARTITION && partition.hasImage,
                            checked = partition.name in selected,
                            skipped = (mode == FlashMode.KEEP_DATA && partition.isUserData) ||
                                (mode == FlashMode.PARTITION && partition.name !in selected),
                            onToggle = { viewModel.togglePartition(partition.name) },
                        )
                    }
                    Hint(
                        when (fw.overview.planSource) {
                            com.atlantz.phoneix.flash.PartitionPlanner.Source.DLINFO -> stringResource(R.string.firmware_source_dlinfo)
                            com.atlantz.phoneix.flash.PartitionPlanner.Source.SYS_PARTITION -> stringResource(R.string.firmware_source_sys)
                        },
                    )
                }

                // ---- 模式
                SectionCard(title = stringResource(R.string.section_mode)) {
                    ModeOption(FlashMode.PARTITION, mode, R.string.mode_partition, R.string.mode_partition_desc) { viewModel.mode.value = it }
                    ModeOption(FlashMode.KEEP_DATA, mode, R.string.mode_keep_data, R.string.mode_keep_data_desc) { viewModel.mode.value = it }
                    ModeOption(FlashMode.PARTITION_ERASE, mode, R.string.mode_partition_erase, R.string.mode_partition_erase_desc) { viewModel.mode.value = it }
                    ModeOption(FlashMode.FULL_ERASE, mode, R.string.mode_full_erase, R.string.mode_full_erase_desc) { viewModel.mode.value = it }
                }
            }

            // ---- 选项
            SectionCard(title = stringResource(R.string.section_options)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.option_verify), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.option_verify_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = verify, onCheckedChange = { viewModel.verify.value = it })
                }
                Text(
                    stringResource(R.string.option_post_action),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(top = 8.dp),
                )
                PostActionOption(PostAction.REBOOT, postAction, R.string.post_reboot) { viewModel.postAction.value = it }
                PostActionOption(PostAction.POWEROFF, postAction, R.string.post_poweroff) { viewModel.postAction.value = it }
                PostActionOption(PostAction.NONE, postAction, R.string.post_none) { viewModel.postAction.value = it }
            }

            // ---- 设备
            SectionCard(title = stringResource(R.string.section_device)) {
                if (devices.isEmpty()) {
                    Hint(stringResource(R.string.device_none))
                } else {
                    for (device in devices) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(device.location.name, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = when {
                                        !device.permission -> stringResource(R.string.device_no_permission)
                                        device.running -> stringResource(R.string.device_running)
                                        else -> stringResource(R.string.device_granted)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (device.permission) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                )
                            }
                            if (!device.permission) {
                                OutlinedButton(onClick = { viewModel.requestPermission(device) }) { Text(stringResource(R.string.device_grant)) }
                            }
                        }
                    }
                }
                Hint(stringResource(R.string.device_hint))
                Hint(stringResource(R.string.device_enter_hint))
            }

            // ---- 固件检查
            firmware?.let { CheckRow(check) }
            Hint(stringResource(R.string.hint_power))
            Spacer(Modifier.size(0.dp))
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun FirmwareInfo(fw: MainViewModel.Firmware, onPick: () -> Unit) {
    Text(fw.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    val info = fw.overview.info
    Text(
        text = stringResource(
            R.string.firmware_format,
            formatBytes(fw.sizeBytes),
            info.headerVersion shr 8,
            info.numFiles,
            info.firmwareId,
            info.hardwareId,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(onClick = onPick) { Text(stringResource(R.string.firmware_change)) }
}

@Composable
private fun PartitionRow(
    partition: FirmwareOverview.Partition,
    selectable: Boolean,
    checked: Boolean,
    skipped: Boolean,
    onToggle: () -> Unit,
) {
    val nameColor = when {
        !partition.hasImage -> MaterialTheme.colorScheme.onSurfaceVariant
        skipped -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (selectable) Modifier.clickable(onClick = onToggle) else Modifier)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectable) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
        } else {
            Spacer(Modifier.width(12.dp))
            when {
                !partition.hasImage -> Icon(
                    Icons.Default.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )

                skipped -> Icon(
                    Icons.Default.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )

                else -> Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(partition.name, color = nameColor, fontWeight = if (partition.hasImage) FontWeight.SemiBold else FontWeight.Normal)
            val details = buildList {
                if (partition.hasImage) add(stringResource(R.string.partition_image, formatBytes(partition.imageBytes)))
                add(
                    if (partition.length > 0) stringResource(R.string.partition_capacity, formatBytes(partition.capacityBytes))
                    else stringResource(R.string.partition_capacity_rest),
                )
                if (partition.isUserData) add(stringResource(R.string.partition_user_data))
                if (!partition.hasImage) add(stringResource(R.string.partition_no_image))
            }
            Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ModeOption(option: FlashMode, current: FlashMode, title: Int, description: Int, onSelect: (FlashMode) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = option == current, onClick = { onSelect(option) }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = option == current, onClick = { onSelect(option) })
        Column(Modifier.padding(start = 4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PostActionOption(option: PostAction, current: PostAction, title: Int, onSelect: (PostAction) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = option == current, onClick = { onSelect(option) }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = option == current, onClick = { onSelect(option) })
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
    }
}

/** 带状态图标的说明；文字换行时图标与首行对齐 */
@Composable
private fun ResultRow(error: Boolean = false, text: @Composable () -> Unit) {
    val iconOffset = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() / 2 - 10.dp }
    Row(Modifier.padding(16.dp)) {
        Box(Modifier.padding(top = iconOffset)) {
            if (error) {
                ErrorIcon()
            } else {
                Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        text()
    }
}

@Composable
private fun CheckRow(check: Check) {
    when (check) {
        Check.Idle -> Unit
        Check.Running -> Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.check_running))
            }
        }

        is Check.Ok -> Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            ResultRow {
                Text(stringResource(R.string.check_ok, check.partitions, formatBytes(check.totalBytes), check.verifiedByFirmware))
            }
        }

        is Check.Problem -> Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            ResultRow(error = true) {
                Text(stringResource(R.string.check_failed, check.message), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}
