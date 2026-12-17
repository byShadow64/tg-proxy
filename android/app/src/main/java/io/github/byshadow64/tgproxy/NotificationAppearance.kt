package io.github.byshadow64.tgproxy

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle

/** System UI owns the shade's light/dark mode. The app supplies the palette and the launcher artwork. */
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
    private val artwork = Icon.createWithResource(context, LauncherIcons.adaptive(iconId))

    fun applyTo(builder: NotificationCompat.Builder, compactOnly: Boolean = false) = builder.apply {
        setSmallIcon(R.drawable.ic_proxy_notification)
        if (!compactOnly) setLargeIcon(artwork)
        setColor(if (compactOnly) iconAccent else accent)
    }

    companion object {
        // Android 12+ reserves both ends of a decorated notification, leaving very little room
        // for the title and two touch targets on small displays or with enlarged text.
        fun needsCompactIcon(config: Configuration) = Build.VERSION.SDK_INT >= 31 &&
            (config.smallestScreenWidthDp in 1..359 || config.fontScale > 1.3f)
    }

    fun applyTo(views: RemoteViews) {
        views.setInt(R.id.notification_reconnect, "setColorFilter", accent)
        views.setInt(R.id.notification_stop, "setBackgroundResource", stopBackground)
    }
}
