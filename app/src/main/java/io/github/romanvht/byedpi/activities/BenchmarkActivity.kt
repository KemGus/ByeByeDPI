package io.github.romanvht.byedpi.activities

import android.app.Activity
import android.os.Bundle
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService

/** Debug-only foreground trampoline used by the local adb benchmark harness. */
class BenchmarkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            when {
                intent?.getBooleanExtra("stop", false) == true -> TestService.stop()
                intent?.getBooleanExtra("start_service", false) == true ->
                    ServiceManager.start(applicationContext, Mode.VPN)
                intent?.getBooleanExtra("stop_service", false) == true -> ServiceManager.stop()
                else -> TestService.start(applicationContext)
            }
        }
        finish()
    }
}
