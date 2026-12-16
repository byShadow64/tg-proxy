package io.github.byshadow64.tgproxy

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.TileService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProxyTileInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test fun onlySystemUiCanBindTheTileAndProxyServiceRemainsPrivate() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = ctx.packageManager
        val intent = Intent(TileService.ACTION_QS_TILE).setPackage(ctx.packageName)
        val tile = pm.queryIntentServices(intent, PackageManager.GET_META_DATA).single().serviceInfo
        assertEquals(ProxyTileService::class.java.name, tile.name)
        assertTrue(tile.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        assertTrue(tile.metaData.getBoolean("android.service.quicksettings.TOGGLEABLE_TILE"))
        assertFalse(tile.metaData.getBoolean("android.service.quicksettings.ACTIVE_TILE"))
        assertFalse(pm.getServiceInfo(ComponentName(ctx, ProxyService::class.java), 0).exported)
    }
}
