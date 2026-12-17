package io.github.byshadow64.tgproxy

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LauncherIconsTest {
    @Test fun onlyOneLauncherRemainsAndHelperLinksStillResolveToMainActivity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        val initial = LauncherIcons.current(context)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val helper = Intent(Intent.ACTION_VIEW, Uri.parse("tgproxy://helper")).setPackage(context.packageName)
        val icons = mutableSetOf<Int>()
        try {
            assertFalse(LauncherIcons.apply(context, "invalid"))
            assertEquals(initial, LauncherIcons.current(context))
            for (id in listOf("sapphire", "pearl", "amber", "emerald")) {
                assertTrue(LauncherIcons.apply(context, id))
                assertTrue(LauncherIcons.apply(context, id))
                assertEquals(id, LauncherIcons.current(context))
                val activity = pm.queryIntentActivities(launcher, 0).single().activityInfo
                assertEquals(LauncherActivity::class.java.name, activity.targetActivity)
                assertNotNull(activity.loadIcon(pm))
                icons += activity.iconResource
                assertEquals(MainActivity::class.java.name, helper.resolveActivity(pm)?.className)
            }
            assertEquals(4, icons.size)
        } finally {
            assertTrue(LauncherIcons.apply(context, initial))
        }
    }
}
