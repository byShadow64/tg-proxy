package io.github.byshadow64.tgproxy

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Only this short-lived screen belongs to a switchable launcher alias. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the task's base intent on MainActivity, so removing the old alias
        // doesn't evict the task. Do not copy data, extras or grants from callers.
        startActivity(Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
