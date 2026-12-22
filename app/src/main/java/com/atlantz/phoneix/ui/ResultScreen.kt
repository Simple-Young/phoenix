package com.atlantz.phoneix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlantz.phoneix.R
import com.atlantz.phoneix.flash.FlashController
import com.atlantz.phoneix.flash.FlashErrorKind

/** 结果页：成功 / 校验告警 / 失败，错误原因与处理建议，导出日志 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResultScreen(state: FlashController.State, onBack: () -> Unit, onExport: () -> Unit) {
    BackHandler(onBack = onBack)
    val failed = state.failed?.error
    val verificationFailures = state.finished?.verificationFailures ?: 0
    val success = failed == null && verificationFailures == 0
    // 取消不算失败：用中性样式，也不需要排错建议
    val cancelled = failed?.kind == FlashErrorKind.CANCELLED

    val (icon, title, tint) = when {
        cancelled -> Triple(Icons.Default.Warning, stringResource(R.string.result_cancelled), MaterialTheme.colorScheme.onSurfaceVariant)
        failed != null -> Triple(Icons.Default.Warning, stringResource(R.string.result_failed), MaterialTheme.colorScheme.error)
        verificationFailures > 0 -> Triple(Icons.Default.Warning, stringResource(R.string.result_warnings_title), MaterialTheme.colorScheme.tertiary)
        else -> Triple(Icons.Default.CheckCircle, stringResource(R.string.result_success), MaterialTheme.colorScheme.primary)
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
        bottomBar = {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onExport, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.export_log)) }
                Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.back)) }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.height(16.dp))
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(72.dp))
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(
                text = stringResource(R.string.result_elapsed, formatDuration(System.currentTimeMillis() - state.startedAt)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (failed != null && !cancelled) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(errorExplanation(failed.kind)), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = failed.message ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (failed == null) {
                Text(
                    text = if (success) stringResource(R.string.result_success_text) else stringResource(R.string.result_warnings, verificationFailures),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (success) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Text(
                text = stringResource(R.string.result_last_log),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.fillMaxWidth(),
            )
            LogView(state.log.takeLast(60))
        }
    }
}

internal fun errorExplanation(kind: FlashErrorKind): Int = when (kind) {
    FlashErrorKind.FIRMWARE_FORMAT -> R.string.error_firmware_format
    FlashErrorKind.FIRMWARE_ENTRY_MISSING -> R.string.error_firmware_entry_missing
    FlashErrorKind.NO_DEVICE -> R.string.error_no_device
    FlashErrorKind.DEVICE_OPEN_FAILED -> R.string.error_device_open_failed
    FlashErrorKind.PERMISSION_DENIED -> R.string.error_permission_denied
    FlashErrorKind.USB_TRANSFER -> R.string.error_usb_transfer
    FlashErrorKind.USB_TIMEOUT -> R.string.error_usb_timeout
    FlashErrorKind.DEVICE_DISCONNECTED -> R.string.error_device_disconnected
    FlashErrorKind.PROTOCOL -> R.string.error_protocol
    FlashErrorKind.INVALID_DEVICE_MODE -> R.string.error_invalid_device_mode
    FlashErrorKind.DRAM_INIT_FAILED -> R.string.error_dram_init_failed
    FlashErrorKind.UBOOT_STARTUP_TIMEOUT -> R.string.error_uboot_startup_timeout
    FlashErrorKind.VERIFY_FAILED -> R.string.error_verify_failed
    FlashErrorKind.BOOT_COMPONENT_MISSING -> R.string.error_boot_component_missing
    FlashErrorKind.CANCELLED -> R.string.error_cancelled
    FlashErrorKind.INTERNAL -> R.string.error_internal
}

