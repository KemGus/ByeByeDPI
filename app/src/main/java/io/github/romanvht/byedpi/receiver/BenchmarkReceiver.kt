package io.github.romanvht.byedpi.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.services.TestService

/** Debug-only entry point used by the local adb benchmark harness. */
class BenchmarkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        when (intent.action) {
            ACTION_START_TEST -> TestService.start(context.applicationContext)
            ACTION_STOP_TEST -> TestService.stop()
        }
    }

    companion object {
        const val ACTION_START_TEST = "io.github.romanvht.byedpi.DEBUG_START_TEST"
        const val ACTION_STOP_TEST = "io.github.romanvht.byedpi.DEBUG_STOP_TEST"
    }
}
