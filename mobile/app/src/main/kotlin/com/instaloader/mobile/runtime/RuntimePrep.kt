package com.instaloader.mobile.runtime

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * One-time runtime setup that bridges Android's native-lib packaging conventions to
 * what PRoot expects.
 *
 * Why this exists:
 *   - Android's packager only extracts files matching `lib*.so` from jniLibs/.
 *   - PRoot is a normal ELF that we ship as `libproot.so` — that works fine.
 *   - PRoot calls dlopen("libtalloc.so.2"), which we ship as `libtalloc.so` because the
 *     versioned `.so.2` name would be skipped at install time on most Android versions.
 *
 * On first launch (and idempotently every launch), we materialize libtalloc.so.2 inside
 * a writable directory (filesDir/runtime-libs) by copying or symlinking from the
 * extracted nativeLibraryDir. ProotLauncher then sets LD_LIBRARY_PATH to that directory.
 */
object RuntimePrep {

    /** Returns the directory that should be on LD_LIBRARY_PATH. */
    fun materializeRuntimeLibs(ctx: Context): File {
        val outDir = Paths.runtimeLibDir(ctx)
        val nativeDir = File(ctx.applicationInfo.nativeLibraryDir)

        val libtallocSource = File(nativeDir, "libtalloc.so")
        if (libtallocSource.exists()) {
            ensureLink(outDir, "libtalloc.so.2", libtallocSource)
            ensureLink(outDir, "libtalloc.so", libtallocSource)
        }

        // Symlink libproot.so to a friendlier name `proot` for log readability when
        // running under adb shell. Optional; ProotLauncher uses libproot.so directly.
        val libproot = File(nativeDir, "libproot.so")
        if (libproot.exists()) ensureLink(outDir, "proot", libproot)

        copyAssetExecutable(ctx, outDir, "proot/loader", "loader")
        copyAssetExecutable(ctx, outDir, "proot/loader32", "loader32")

        return outDir
    }

    private fun copyAssetExecutable(ctx: Context, outDir: File, assetPath: String, name: String) {
        val target = File(outDir, name)
        if (target.exists() && target.length() > 0) {
            target.setExecutable(true, false)
            return
        }
        try {
            ctx.assets.open(assetPath).use { src ->
                target.outputStream().use { src.copyTo(it) }
            }
            target.setExecutable(true, false)
        } catch (_: Throwable) {
            target.delete()
        }
    }

    private fun ensureLink(parent: File, name: String, target: File) {
        val link = File(parent, name)
        val linkPath = link.toPath()
        if (Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
            // If it points at the right thing, leave it. Otherwise replace.
            try {
                if (Files.isSymbolicLink(linkPath) &&
                    Files.readSymbolicLink(linkPath).toString() == target.absolutePath
                ) return
            } catch (_: Throwable) { /* fall through */ }
            Files.deleteIfExists(linkPath)
        }
        try {
            Files.createSymbolicLink(linkPath, target.toPath())
        } catch (_: Throwable) {
            // Some filesystems block symlinks; fall back to a plain copy.
            Files.deleteIfExists(linkPath)
            target.inputStream().use { src -> link.outputStream().use { src.copyTo(it) } }
        }
    }
}
