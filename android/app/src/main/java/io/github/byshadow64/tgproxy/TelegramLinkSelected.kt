package io.github.byshadow64.tgproxy

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.edit
import androidx.core.net.toUri

/** A chooser selection is a hint, not proof that the user saved the proxy in Telegram. */
internal class TelegramLinkSelected : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val port = intent.getIntExtra(PORT, 0)
        if (port in 1..65535) remember(context, port)
    }

    companion object {
        private const val PORT = "local_port"
        private fun history(context: Context) =
            context.getSharedPreferences("tgproxy.telegram.ports", Context.MODE_PRIVATE)

        fun known(context: Context, port: Int) = history(context).getBoolean(port.toString(), false)

        fun remember(context: Context, port: Int) {
            history(context).edit { putBoolean(port.toString(), true) }
        }

        // Only the port crosses this boundary. Do not retain client names, links or credentials.
        fun callback(context: Context, port: Int) = PendingIntent.getBroadcast(
            context, port, Intent(context, TelegramLinkSelected::class.java).putExtra(PORT, port),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT,
        ).intentSender
    }
}

/** Resolve the same clients as the link chooser, then open a regular launcher activity. */
internal fun Context.telegramLaunchIntent(): Intent? {
    val probe = Intent(Intent.ACTION_VIEW, "tg://proxy".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
    @Suppress("DEPRECATION")
    val clients = packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
        .map { it.activityInfo.packageName }.distinct()
        .mapNotNull { packageManager.getLaunchIntentForPackage(it) }
    val first = clients.firstOrNull() ?: return null
    if (clients.size == 1) return first
    return Intent.createChooser(first, getString(R.string.telegram_open_app))
        .putExtra(Intent.EXTRA_ALTERNATE_INTENTS, clients.drop(1).toTypedArray())
}
