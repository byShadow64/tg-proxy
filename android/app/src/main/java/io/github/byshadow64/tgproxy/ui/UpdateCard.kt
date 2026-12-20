package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.BuildConfig
import io.github.byshadow64.tgproxy.UpdatePhase
import io.github.byshadow64.tgproxy.UpdateUiState
import java.util.Locale
import java.util.Date
import java.util.TimeZone

@Composable
internal fun UpdateCard(state: UpdateUiState, actions: TgProxyActions, settings: Boolean = false) {
    GlassPanel(Modifier.fillMaxWidth().testTag("update_card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.update_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            val text = when (state.phase) {
                UpdatePhase.IDLE -> stringResource(if (state.automatic) R.string.update_intro else R.string.update_intro_manual)
                UpdatePhase.CHECKING -> stringResource(R.string.update_checking)
                UpdatePhase.CURRENT -> stringResource(when {
                    state.stableChannel == BuildConfig.STABLE -> R.string.update_current
                    state.stableChannel -> R.string.update_wait_for_stable
                    else -> R.string.update_wait_for_dev
                })
                UpdatePhase.AVAILABLE -> stringResource(R.string.update_available, state.version)
                UpdatePhase.DOWNLOADING -> stringResource(R.string.update_downloading,
                    if (state.total > 0) (state.bytes * 100 / state.total).toInt().coerceIn(0, 100) else 0)
                UpdatePhase.VERIFYING -> stringResource(R.string.update_verifying)
                UpdatePhase.READY -> stringResource(R.string.update_ready)
                UpdatePhase.INSTALLING -> stringResource(R.string.update_installing)
                UpdatePhase.CONFIRM -> stringResource(R.string.update_confirm)
                UpdatePhase.ERROR -> stringResource(if (state.errorRes != 0) state.errorRes else R.string.update_network_error)
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("update_status"))
            // A failed or cancelled Android installation retains the verified APK
            // and returns to READY so it can be retried. Keep its outcome visible
            // separately; READY describes the file, not installation success.
            if (state.errorRes != 0 && state.phase != UpdatePhase.ERROR) {
                Text(stringResource(state.errorRes), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("update_error").semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (state.phase == UpdatePhase.DOWNLOADING) {
                LinearProgressIndicator(progress = { if (state.total > 0) (state.bytes.toFloat() / state.total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.update_size, String.format(Locale.getDefault(), "%.1f", state.bytes / 1048576.0),
                    String.format(Locale.getDefault(), "%.1f", state.total / 1048576.0)), style = MaterialTheme.typography.bodySmall)
            } else if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.notes.isNotBlank() && state.phase in setOf(UpdatePhase.AVAILABLE, UpdatePhase.READY)) {
                Text(
                    state.notes,
                    Modifier.fillMaxWidth().glassSurface(radius = 14.dp, inset = true).padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            when (state.phase) {
                UpdatePhase.AVAILABLE -> GlassButton(primary = true, enabled = !state.taskActive,
                    onClick = actions.onDownloadUpdate, modifier = Modifier.fillMaxWidth().testTag("update_download")) {
                    Text(stringResource(R.string.update_download))
                }
                UpdatePhase.READY, UpdatePhase.CONFIRM -> GlassButton(primary = true,
                    enabled = !state.taskActive || state.phase == UpdatePhase.CONFIRM,
                    onClick = actions.onInstallUpdate, modifier = Modifier.fillMaxWidth().testTag("update_install")) {
                    Text(stringResource(R.string.update_install))
                }
                UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING -> TextButton(onClick = actions.onCancelUpdate, modifier = Modifier.fillMaxWidth().testTag("update_cancel")) {
                    Text(stringResource(R.string.update_cancel))
                }
                UpdatePhase.INSTALLING -> Unit
                else -> GlassButton(enabled = !state.taskActive, onClick = actions.onCheckUpdate,
                    modifier = Modifier.fillMaxWidth().testTag("update_check")) {
                    Text(stringResource(R.string.update_check))
                }
            }
            if (settings) {
                val context = LocalContext.current
                val locale = LocalConfiguration.current.locales[0]
                val is24Hour = android.text.format.DateFormat.is24HourFormat(context)
                val timezone = TimeZone.getDefault().id
                val checkedAt = remember(state.lastChecked, context, locale, is24Hour, timezone) {
                    if (state.lastChecked > 0) {
                        val date = Date(state.lastChecked)
                        android.text.format.DateFormat.getDateFormat(context).format(date) + " " +
                            android.text.format.DateFormat.getTimeFormat(context).format(date)
                    } else null
                }
                Text(if (checkedAt == null) stringResource(R.string.update_not_checked)
                    else stringResource(R.string.update_last_checked, checkedAt),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("update_last_checked"))
                Text(stringResource(R.string.update_install_note), style = MaterialTheme.typography.bodySmall)
                UpdateOption(stringResource(R.string.update_automatic), "update_auto_check", state.automatic) {
                    actions.onUpdateOptions(it, state.wifiDownload)
                }
                UpdateOption(stringResource(R.string.update_wifi), "update_auto_download", state.wifiDownload) {
                    actions.onUpdateOptions(state.automatic, it)
                }
                if (BuildConfig.STABLE) {
                    UpdateOption(stringResource(R.string.update_dev), "update_dev",
                        !state.stableChannel, state.canChangeChannel) { actions.onStableChannel(!it) }
                    Text(stringResource(R.string.update_dev_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    UpdateOption(stringResource(R.string.update_stable), "update_stable",
                        state.stableChannel, state.canChangeChannel, actions.onStableChannel)
                    Text(stringResource(R.string.update_stable_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!state.busy && state.phase in setOf(UpdatePhase.AVAILABLE, UpdatePhase.READY)) TextButton(enabled = !state.taskActive, onClick = actions.onCheckUpdate,
                    modifier = Modifier.fillMaxWidth().testTag("update_check_again")) { Text(stringResource(R.string.update_check)) }
            }
        }
    }
}

@Composable
private fun UpdateOption(label: String, tag: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
