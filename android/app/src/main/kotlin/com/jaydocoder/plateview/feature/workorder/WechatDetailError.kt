package com.jaydocoder.plateview.feature.workorder

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jaydocoder.plateview.PlateViewDimensions
import com.jaydocoder.plateview.data.network.AppError

@Composable
internal fun WechatDetailError(error: AppError, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(PlateViewDimensions.pageHorizontal),
        verticalArrangement = Arrangement.spacedBy(PlateViewDimensions.compactSpacing),
    ) {
        Text(error.message, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text("诊断编号：${error.requestId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error.retryable) TextButton(onClick = onRetry) { Text("重试") }
    }
}
