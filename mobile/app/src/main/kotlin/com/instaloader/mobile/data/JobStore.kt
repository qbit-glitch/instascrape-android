package com.instaloader.mobile.data

import android.content.Context
import android.net.Uri
import androidx.core.content.edit

/**
 * SharedPreferences-backed store for the most recent scrape job's parameters.
 * Persists across app kills so the foreground service can resume on reboot.
 */
class JobStore(ctx: Context) {

    private val prefs = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var profile: String?
        get() = prefs.getString(KEY_PROFILE, null)
        set(v) = prefs.edit { putString(KEY_PROFILE, v) }

    var maxPosts: Int
        get() = sanitizeMaxPosts(prefs.getInt(KEY_MAX, DEFAULT_MAX_POSTS))
        set(v) = prefs.edit { putInt(KEY_MAX, sanitizeMaxPosts(v)) }

    var postDelayMs: Int
        get() = sanitizePostDelayMs(prefs.getInt(KEY_POST_DELAY_MS, DEFAULT_POST_DELAY_MS))
        set(v) = prefs.edit { putInt(KEY_POST_DELAY_MS, sanitizePostDelayMs(v)) }

    var reelsOnly: Boolean
        get() = prefs.getBoolean(KEY_REELS, false)
        set(v) = prefs.edit { putBoolean(KEY_REELS, v) }

    /** SAF tree URI for the user's chosen export folder. */
    var outputTreeUri: Uri?
        get() = prefs.getString(KEY_OUT_URI, null)?.let(Uri::parse)
        set(v) = prefs.edit { putString(KEY_OUT_URI, v?.toString()) }

    var rootfsReady: Boolean
        get() = prefs.getBoolean(KEY_RFS_READY, false)
        set(v) = prefs.edit { putBoolean(KEY_RFS_READY, v) }

    var loggedIn: Boolean
        get() = prefs.getBoolean(KEY_LOGGED_IN, false)
        set(v) = prefs.edit { putBoolean(KEY_LOGGED_IN, v) }

    companion object {
        const val DEFAULT_MAX_POSTS = 10
        const val MIN_MAX_POSTS = 1
        const val MAX_MAX_POSTS = 1_000

        const val DEFAULT_POST_DELAY_MS = 1_000
        const val MIN_POST_DELAY_MS = 20
        const val MAX_POST_DELAY_MS = 5_000
        const val POST_DELAY_STEP_MS = 20

        private const val NAME = "instascrape_jobs"
        private const val KEY_PROFILE = "profile"
        private const val KEY_MAX = "max_posts"
        private const val KEY_POST_DELAY_MS = "post_delay_ms"
        private const val KEY_REELS = "reels_only"
        private const val KEY_OUT_URI = "out_uri"
        private const val KEY_RFS_READY = "rootfs_ready"
        private const val KEY_LOGGED_IN = "logged_in"

        fun sanitizeMaxPosts(value: Int): Int =
            value.coerceIn(MIN_MAX_POSTS, MAX_MAX_POSTS)

        fun sanitizePostDelayMs(value: Int): Int =
            value.coerceIn(MIN_POST_DELAY_MS, MAX_POST_DELAY_MS)
    }
}
