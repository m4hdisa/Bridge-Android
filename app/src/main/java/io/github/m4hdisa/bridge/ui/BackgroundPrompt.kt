package io.github.m4hdisa.bridge.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.m4hdisa.bridge.AppModel
import io.github.m4hdisa.bridge.KeepUp
import io.github.m4hdisa.bridge.R

/**
 * Once after install: asks the user to let Bridge run in the background, and opens Bridge's page in
 * the phone's settings for it. Android's own one-tap question needs a permission Play Protect
 * holds against apps, so the user sets it there (see KeepUp.ask).
 */
@Composable
fun BackgroundPrompt(model: AppModel) {
    if (!model.backgroundPrompt) return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { model.closeBackgroundPrompt() },
        containerColor = Bridge.popover,
        title = { Text(stringResource(R.string.background_title), style = MaterialTheme.typography.titleLarge) },
        text = { Text(stringResource(R.string.background_prompt_text), style = MaterialTheme.typography.bodyMedium, color = Bridge.mutedForeground) },
        confirmButton = {
            TextButton(onClick = {
                model.closeBackgroundPrompt()
                KeepUp.ask(context)
            }) { Text(stringResource(R.string.background_allow), color = Bridge.brand) }
        },
        dismissButton = {
            TextButton(onClick = { model.closeBackgroundPrompt() }) { Text(stringResource(R.string.background_later), color = Bridge.foreground) }
        },
    )
}
