package app.pwhs.blockads

import android.app.Application
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.di.appModule
import app.pwhs.blockads.worker.DailySummaryScheduler
import app.pwhs.blockads.worker.FilterUpdateScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import timber.log.Timber
import timber.log.Timber.DebugTree
import app.pwhs.blockads.utils.CrashReportingManager
import app.pwhs.blockads.utils.FileLoggingTree


class BlockAdsApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidLogger()
            androidContext(this@BlockAdsApplication)
            modules(appModule)
        }

        if (BuildConfig.DEBUG) {
            Timber.plant(DebugTree())
        }

        // The browser runs in ":browser" so a heavy WebView can't get the VPN process killed.
        // It only needs Koin; VPN/scheduler/log-file setup belongs to the main process alone.
        if (isBrowserProcess()) return

        // Plant File logging tree for all builds to allow log export
        Timber.plant(FileLoggingTree(this))
        redirectGoStderr()

        // Schedule auto-update for filter lists after Koin is initialized
        val appPreferences: AppPreferences by inject()
        val geoIpManager: app.pwhs.blockads.data.geoip.GeoIpManager by inject()
        applicationScope.launch {
            // Restore Crash Reporting state dynamically
            val isCrashReportingEnabled = appPreferences.crashReportingEnabled.first()
            CrashReportingManager.toggleSentry(this@BlockAdsApplication, isCrashReportingEnabled)

            // Move v6.3.0 single-config users onto the multi-profile schema.
            appPreferences.migrateLegacyWgConfigIfNeeded()

            FilterUpdateScheduler.scheduleFilterUpdate(this@BlockAdsApplication, appPreferences)
            app.pwhs.blockads.worker.ConfigUpdateScheduler.scheduleConfigUpdate(this@BlockAdsApplication, appPreferences)
            app.pwhs.blockads.ui.browser.rules.BrowserRuleUpdateWorker.schedule(this@BlockAdsApplication)
            app.pwhs.blockads.worker.GeoIpUpdateWorker.schedule(this@BlockAdsApplication)
            app.pwhs.blockads.worker.VpnWatchdogWorker.schedule(this@BlockAdsApplication)

            // Schedule daily summary only if enabled
            if (appPreferences.dailySummaryEnabled.first()) {
                DailySummaryScheduler.scheduleDailySummary(this@BlockAdsApplication)
            }

            // Warm up GeoIP database on IO thread
            app.pwhs.blockads.data.geoip.GeoIpLookup.init(this@BlockAdsApplication)

            // Fetch GeoIP database dynamically on fresh install if not present
            if (!geoIpManager.isDatabaseAvailable()) {
                geoIpManager.checkAndUpdate(force = false)
            }
        }

        // Trusted Wi-Fi networks (#197): auto-pause/resume on SSID change.
        app.pwhs.blockads.service.TrustedNetworkManager(this, appPreferences).start()
    }

    private fun isBrowserProcess(): Boolean {
        val name = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            runCatching {
                java.io.File("/proc/self/cmdline").readText().trimEnd('\u0000')
            }.getOrDefault("")
        }
        return name.endsWith(BROWSER_PROCESS_SUFFIX)
    }

    /** Go engine logs only go to stderr, which Android discards — keep them in a file. */
    private fun redirectGoStderr() {
        runCatching {
            val dir = java.io.File(cacheDir, "logs").apply { mkdirs() }
            val file = java.io.File(dir, "go_stderr.txt")
            if (file.length() > 5L * 1024 * 1024) {
                file.renameTo(java.io.File(dir, "go_stderr_old.txt"))
            }
            val err = tunnel.Tunnel.redirectStderr(file.absolutePath)
            if (err.isNotEmpty()) Timber.w("Go stderr redirect failed: $err")
        }.onFailure { Timber.w(it, "Go stderr redirect failed") }
    }

    companion object {
        const val BROWSER_PROCESS_SUFFIX = ":browser"
    }
}
