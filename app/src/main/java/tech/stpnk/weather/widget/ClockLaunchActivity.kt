package tech.stpnk.weather.widget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.AlarmClock

/** Opens the clock selected by Android, with fallbacks for clock apps without SHOW_ALARMS. */
class ClockLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (!launch(Intent(AlarmClock.ACTION_SHOW_ALARMS))) {
                for (packageName in CLOCK_PACKAGES) {
                    val intent = packageManager.getLaunchIntentForPackage(packageName) ?: continue
                    if (launch(intent)) break
                }
            }
        } finally {
            finish()
        }
    }

    private fun launch(intent: Intent): Boolean = try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    companion object {
        private val CLOCK_PACKAGES = listOf(
            "com.sec.android.app.clockpackage",
            "com.google.android.deskclock",
            "com.android.deskclock",
            "com.huawei.deskclock",
        )
    }
}
