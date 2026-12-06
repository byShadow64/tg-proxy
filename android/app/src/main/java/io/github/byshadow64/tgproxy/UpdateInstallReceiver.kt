package io.github.byshadow64.tgproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != context.packageName + ".UPDATE_RESULT") return
        val pending = goAsync()
        try {
            UpdateManager.initialize(context, intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
            UpdateManager.installerResultWhenReady(Intent(intent)) { pending.finish() }
        } catch (_: Exception) { pending.finish() }
    }
}
