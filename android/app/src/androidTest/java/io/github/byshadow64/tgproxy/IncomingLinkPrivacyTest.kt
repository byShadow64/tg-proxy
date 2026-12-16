package io.github.byshadow64.tgproxy

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class IncomingLinkPrivacyTest {
    @Test fun rejectedViewPayloadIsRemovedOnLaunchAndAfterRecreation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val input = "https://guest.invalid/invite/synthetic-only"
        // Explicit ACTION_VIEW avoids both external handlers and launcher update checks.
        val launch = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(input)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            clipData = ClipData.newPlainText("fixture", input)
            putExtra(Intent.EXTRA_TEXT, input)
            putExtra("show_updates", true)
        }
        // The data URI is intentionally gone by RESUMED, so match by activity instance.
        val resumed = LinkedBlockingQueue<MainActivity>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.RESUMED) resumed.offer(activity)
        }
        monitor.addLifecycleCallback(callback)
        try {
            context.startActivity(launch)
            val first = checkNotNull(resumed.poll(12, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertClean(first); first.recreate() }
            val second = checkNotNull(resumed.poll(12, TimeUnit.SECONDS))
            assertTrue(first !== second)
            instrumentation.runOnMainSync { assertClean(second); second.finish() }
            instrumentation.waitForIdleSync()
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun assertClean(activity: MainActivity) {
        val retained = activity.intent
        assertEquals(Intent.ACTION_VIEW, retained.action)
        assertEquals(activity.componentName, retained.component)
        assertTrue("Retained data URI", retained.data == null)
        assertTrue("Retained ClipData", retained.clipData == null)
        assertFalse("Retained shared text", retained.hasExtra(Intent.EXTRA_TEXT))
        assertFalse("Retained update request", retained.hasExtra("show_updates"))
    }
}
