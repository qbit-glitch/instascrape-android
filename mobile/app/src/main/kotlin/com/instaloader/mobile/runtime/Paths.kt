package com.instaloader.mobile.runtime

import android.content.Context
import java.io.File

/**
 * Canonical paths used by the runtime layer. Everything below filesDir is private to the
 * app and survives normal uninstall protections; user-visible exports go via SAF, not here.
 */
object Paths {

    fun rootfsDir(ctx: Context): File =
        File(ctx.filesDir, "rootfs").apply { mkdirs() }

    /** Path to the bundled PRoot binary in the APK's lib dir. */
    fun prootBinary(ctx: Context): File =
        File(ctx.applicationInfo.nativeLibraryDir, "libproot.so")
            .takeIf { it.exists() }
            ?: File(ctx.applicationInfo.nativeLibraryDir, "proot")

    fun stateJson(ctx: Context): File =
        File(rootfsDir(ctx), "opt/scraper/state.json")

    /** Encrypted durable copy of the user's Playwright storage state. */
    fun encryptedSession(ctx: Context): File =
        File(ctx.filesDir, "session/instagram_state.enc")

    /** Where the scraper writes its output files inside the rootfs. */
    fun scrapedImagesDir(ctx: Context, profile: String): File =
        File(rootfsDir(ctx), "opt/scraper/images/$profile")

    /** Marker file written after a successful rootfs extraction. */
    fun rootfsReadyMarker(ctx: Context): File =
        File(rootfsDir(ctx), ".ready")

    /** Writable lib dir we can populate with versioned-named SOs that Android's
     *  packager won't ship as-is (e.g. libtalloc.so.2). LD_LIBRARY_PATH points here. */
    fun runtimeLibDir(ctx: Context): File =
        File(ctx.filesDir, "runtime-libs").apply { mkdirs() }

    fun scraperTmpBaseDir(ctx: Context): File =
        File(ctx.cacheDir, "scraper-runs").apply { mkdirs() }
}
