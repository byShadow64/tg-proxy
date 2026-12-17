package io.github.byshadow64.tgproxy

import android.content.Context
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle

/** Keep the status icon separate from the palette of the notification controls. */
internal class NotificationAppearance(context: Context) {
    private val iconId = try {
        LauncherIcons.current(context)
    } catch (_: RuntimeException) {
        GlassStyle.EMERALD.id
    }
    private val appearance = AppearancePreferences.from(context).read(iconId)
    @ColorRes private fun accentResource(style: GlassStyle) = when (style) {
        GlassStyle.EMERALD -> R.color.notification_action
        GlassStyle.SAPPHIRE -> R.color.notification_action_sapphire
        GlassStyle.PEARL -> R.color.notification_action_pearl
        GlassStyle.AMBER -> R.color.notification_action_amber
    }
    private val accent = context.getColor(accentResource(appearance.style))
    private val iconAccent = context.getColor(accentResource(appearance.icon))
    @DrawableRes private val stopBackground = when (appearance.style) {
        GlassStyle.EMERALD -> R.drawable.notification_stop_background
        GlassStyle.SAPPHIRE -> R.drawable.notification_stop_sapphire
        GlassStyle.PEARL -> R.drawable.notification_stop_pearl
        GlassStyle.AMBER -> R.drawable.notification_stop_amber
    }
    private val mark = IconCompat.createWithResource(context, R.drawable.ic_proxy_notification).setTint(iconAccent)

    fun applyTo(builder: NotificationCompat.Builder) = builder.apply {
        // A large icon occupies a second slot next to the expand arrow on HyperOS.
        setSmallIcon(mark)
        setColor(iconAccent)
    }

    fun applyTo(views: RemoteViews) {
        views.setInt(R.id.notification_reconnect, "setColorFilter", accent)
        views.setInt(R.id.notification_stop, "setBackgroundResource", stopBackground)
    }
}
