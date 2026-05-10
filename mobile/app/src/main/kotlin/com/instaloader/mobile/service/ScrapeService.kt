package com.instaloader.mobile.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.instaloader.mobile.InstaScrapeApp
import com.instaloader.mobile.MainActivity
import com.instaloader.mobile.R
import com.instaloader.mobile.data.JobStore
import com.instaloader.mobile.runtime.ScrapeEvent
import com.instaloader.mobile.runtime.ScraperRunner
import com.instaloader.mobile.runtime.SessionManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Foreground service that runs the scraper subprocess.
 *
 * Uses LifecycleService so we can collect Flows in a structured-concurrency way.
 */
class ScrapeService : LifecycleService() {

    private var job: Job? = null

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val profile = intent.getStringExtra(EXTRA_PROFILE) ?: return START_NOT_STICKY
                val maxPosts = intent.getIntExtra(EXTRA_MAX, 10)
                val postDelayMs = JobStore.sanitizePostDelayMs(
                    intent.getIntExtra(EXTRA_POST_DELAY_MS, JobStore.DEFAULT_POST_DELAY_MS),
                )
                val reels = intent.getBooleanExtra(EXTRA_REELS, false)
                val outBind = intent.getStringExtra(EXTRA_OUT_BIND)
                startForeground(NOTIF_ID, buildNotification(profile, 0, maxPosts))
                kickoff(profile, maxPosts, postDelayMs, reels, outBind)
            }
            ACTION_STOP -> {
                stopScrape()
            }
        }
        return START_STICKY
    }

    private fun kickoff(profile: String, maxPosts: Int, postDelayMs: Int, reelsOnly: Boolean, outBind: String?) {
        job?.cancel()
        job = lifecycleScope.launch {
            val runner = ScraperRunner(this@ScrapeService)
            val session = SessionManager(this@ScrapeService)
            var done = 0
            var total = maxPosts
            _events.emit(ScrapeEvent.Started(profile, maxPosts))
            runner.runScrape(profile, maxPosts, postDelayMs, reelsOnly, outBind).collect { ev ->
                _events.emit(ev)
                when (ev) {
                    is ScrapeEvent.PostsFound -> {
                        total = ev.count
                        updateNotification(profile, done, total)
                    }
                    is ScrapeEvent.PostStarted -> {
                        done = ev.index
                        updateNotification(profile, done, total)
                    }
                    is ScrapeEvent.AuthExpired -> {
                        session.clearSessionAndWait()
                    }
                    is ScrapeEvent.Completed -> {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    is ScrapeEvent.Cancelled -> Unit
                    else -> Unit
                }
            }
        }
    }

    override fun onDestroy() {
        job?.cancel()
        ScraperRunner.killRunningScrapers(this)
        super.onDestroy()
    }

    private fun stopScrape() {
        job?.cancel()
        job = null
        ScraperRunner.killRunningScrapers(this)
        _events.tryEmit(ScrapeEvent.Cancelled)
        _events.tryEmit(ScrapeEvent.Completed(ScraperRunner.CANCEL_EXIT_CODE))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ----- notification -----

    private fun updateNotification(profile: String, done: Int, total: Int) {
        val nm = androidx.core.content.ContextCompat
            .getSystemService(this, android.app.NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(profile, done, total))
    }

    private fun buildNotification(profile: String, done: Int, total: Int): Notification {
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ScrapeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, InstaScrapeApp.CH_SCRAPE)
            .setContentTitle(getString(R.string.notif_scrape_title, profile))
            .setContentText(getString(R.string.notif_scrape_text, done, total))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(total, done, total <= 0)
            .setOngoing(true)
            .setContentIntent(tap)
            .addAction(0, getString(R.string.progress_cancel), cancel)
            .build()
    }

    companion object {
        const val ACTION_START = "com.instaloader.mobile.action.START"
        const val ACTION_STOP = "com.instaloader.mobile.action.STOP"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_MAX = "max_posts"
        const val EXTRA_POST_DELAY_MS = "post_delay_ms"
        const val EXTRA_REELS = "reels_only"
        const val EXTRA_OUT_BIND = "out_bind"
        const val NOTIF_ID = 4001

        private val _events = MutableSharedFlow<ScrapeEvent>(replay = 32, extraBufferCapacity = 256)
        val events: SharedFlow<ScrapeEvent> get() = _events.asSharedFlow()

        fun start(
            ctx: Context,
            profile: String,
            maxPosts: Int,
            postDelayMs: Int = JobStore.DEFAULT_POST_DELAY_MS,
            reelsOnly: Boolean = false,
            outputBindHostPath: String? = null,
        ) {
            val i = Intent(ctx, ScrapeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PROFILE, profile)
                putExtra(EXTRA_MAX, maxPosts)
                putExtra(EXTRA_POST_DELAY_MS, JobStore.sanitizePostDelayMs(postDelayMs))
                putExtra(EXTRA_REELS, reelsOnly)
                putExtra(EXTRA_OUT_BIND, outputBindHostPath)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ScrapeService::class.java).setAction(ACTION_STOP))
        }
    }
}
