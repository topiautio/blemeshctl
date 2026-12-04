package io.github.topiautio.blemeshctl.quick

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * An invisible activity that starts the quick-action service and closes at once. It is used only
 * when Android refuses to start the service directly from a tile tap. It shows nothing, so it is
 * not a launch screen.
 */
@SuppressLint("CustomSplashScreen")
class QuickLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_SERVICE, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_SERVICE)
        }
        // Only our own service is started, whatever the extra says.
        if (service?.component?.className == QuickActionService::class.java.name) {
            startForegroundService(Intent(service).setPackage(packageName))
        }
        finish()
    }

    companion object {
        private const val EXTRA_SERVICE = "service"

        fun intent(context: Context, service: Intent): Intent =
            Intent(context, QuickLaunchActivity::class.java).putExtra(EXTRA_SERVICE, service)
    }
}
