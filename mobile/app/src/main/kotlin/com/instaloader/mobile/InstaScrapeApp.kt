package com.instaloader.mobile

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.instaloader.mobile.runtime.SessionManager
import com.instaloader.mobile.runtime.ScraperRunner

class InstaScrapeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // If the app/process was killed mid-scrape, remove any stale
        // plaintext Playwright state before the UI or service starts.
        SessionManager(this).deletePlaintextState()
        ScraperRunner.deleteStaleRunTemps(this)
        registerNotificationChannels()
    }

    private fun registerNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CH_SCRAPE,
            getString(R.string.notif_channel_scrape),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_scrape_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        const val CH_SCRAPE = "scrape"
    }
}
