package com.atlantz.phoneix.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.atlantz.phoneix.flash.FlashController

private enum class Page { PREPARE, FLASH, RESULT }

/** 根界面：按烧录状态在 准备 → 烧录 → 结果 三页之间切换 */
@Composable
fun PhoneixApp(viewModel: MainViewModel, onStart: () -> Unit, onExportLog: () -> Unit) {
    val flash by FlashController.state.collectAsStateWithLifecycle()
    val page = when {
        flash.running -> Page.FLASH
        flash.isDone -> Page.RESULT
        else -> Page.PREPARE
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (page) {
            Page.PREPARE -> PrepareScreen(viewModel, onStart)
            Page.FLASH -> FlashScreen(flash, onCancel = FlashController::cancel)
            Page.RESULT -> ResultScreen(flash, onBack = FlashController::reset, onExport = onExportLog)
        }
    }
}
