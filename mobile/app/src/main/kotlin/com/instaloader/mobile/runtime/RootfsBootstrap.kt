package com.instaloader.mobile.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Streamed events from the bootstrap flow, drives the SetupScreen progress UI. */
sealed class BootstrapEvent {
    data class Downloading(val bytesRead: Long, val totalBytes: Long) : BootstrapEvent()
    data class Extracting(val entries: Long) : BootstrapEvent()
    data object PayloadStaged : BootstrapEvent()
    data object Done : BootstrapEvent()
    data class Failed(val cause: Throwable) : BootstrapEvent()
}

/**
 * Downloads the prebuilt rootfs tarball, extracts it under filesDir/rootfs, then copies the
 * scraper payload (ig_playwright.py + scrape_posts.py shipped via APK assets) into
 * /opt/scraper/ inside the rootfs.
 *
 * Runs on Dispatchers.IO. Emits BootstrapEvent so the UI can show a progress bar.
 */
class RootfsBootstrap(private val ctx: Context) {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.MINUTES)   // rootfs takes a while on slow networks
        .build()

    fun run(): Flow<BootstrapEvent> = flow {
        try {
            val rootfsDir = Paths.rootfsDir(ctx)
            val readyMarker = Paths.rootfsReadyMarker(ctx)
            if (readyMarker.exists()) {
                if (readyMarker.readText().trim() == ROOTFS_VERSION) {
                    emit(BootstrapEvent.Done)
                    return@flow
                }
                rootfsDir.deleteRecursively()
                rootfsDir.mkdirs()
            }

            // 1) Prepare the tarball in cacheDir (from bundled APK asset when present,
            // otherwise from ROOTFS_URL).
            val tarball = File(ctx.cacheDir, "rootfs.tar.xz")
            prepareTarball(tarball) { read, total ->
                emit(BootstrapEvent.Downloading(read, total))
            }
            verifyRootfsArchive(tarball)

            // 2) Extract to rootfsDir.
            extract(tarball, rootfsDir) { count -> emit(BootstrapEvent.Extracting(count)) }

            // 3) Copy our scraper payload from APK assets into the rootfs.
            stagePayload(rootfsDir)
            emit(BootstrapEvent.PayloadStaged)

            // 4) Mark ready, clean up tarball.
            readyMarker.writeText("$ROOTFS_VERSION\n")
            tarball.delete()
            emit(BootstrapEvent.Done)
        } catch (t: Throwable) {
            emit(BootstrapEvent.Failed(t))
        }
    }.flowOn(Dispatchers.IO)

    /** Re-extracts and re-stages even if the marker exists. Used by an in-app "Reset runtime" action. */
    fun reset() {
        Paths.rootfsReadyMarker(ctx).delete()
        Paths.rootfsDir(ctx).deleteRecursively()
    }

    private suspend fun downloadTo(url: String, dest: File, onProgress: suspend (Long, Long) -> Unit) {
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("rootfs download HTTP ${resp.code}")
            val total = resp.body?.contentLength() ?: -1L
            val src = resp.body?.byteStream() ?: throw IOException("empty rootfs body")
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024)
                var read = 0L
                var lastReported = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (read - lastReported > 512 * 1024) {
                        onProgress(read, total)
                        lastReported = read
                    }
                }
                onProgress(read, total)
            }
        }
    }

    private suspend fun prepareTarball(dest: File, onProgress: suspend (Long, Long) -> Unit) {
        if (copyBundledRootfsTo(dest, onProgress)) return
        if (!isDebuggable() && ROOTFS_URL.startsWith("http://")) {
            throw IOException("Release builds require a bundled rootfs or an HTTPS rootfs URL.")
        }
        downloadTo(ROOTFS_URL, dest, onProgress)
    }

    private suspend fun copyBundledRootfsTo(dest: File, onProgress: suspend (Long, Long) -> Unit): Boolean {
        val assets = ctx.assets.list(ROOTFS_ASSET_DIR).orEmpty()
        if (ROOTFS_ARCHIVE_NAME !in assets) return false

        val assetPath = "$ROOTFS_ASSET_DIR/$ROOTFS_ARCHIVE_NAME"
        val total = runCatching {
            ctx.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)

        ctx.assets.open(assetPath).use { input ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024)
                var read = 0L
                var lastReported = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (read - lastReported > 512 * 1024) {
                        onProgress(read, total)
                        lastReported = read
                    }
                }
                onProgress(read, total)
            }
        }
        return true
    }

    private suspend fun extract(tarball: File, target: File, onProgress: suspend (Long) -> Unit) {
        target.mkdirs()
        BufferedInputStream(tarball.inputStream()).use { fis ->
            XZInputStream(fis).use { xz ->
                TarArchiveInputStream(xz).use { tar ->
                    var entry: TarArchiveEntry? = tar.nextEntry
                    var n = 0L
                    while (entry != null) {
                        val entryFile = File(target, entry.name)
                        if (!entryFile.canonicalPath.startsWith(target.canonicalPath)) {
                            throw IOException("path traversal: ${entry.name}")
                        }
                        when {
                            entry.isDirectory -> entryFile.mkdirs()
                            entry.isSymbolicLink -> {
                                val linkTarget = java.nio.file.Paths.get(entry.linkName).normalize()
                                if (linkTarget.isAbsolute || linkTarget.startsWith("..")) {
                                    throw IOException("unsafe symlink target: ${entry.name} -> ${entry.linkName}")
                                }
                                entryFile.parentFile?.mkdirs()
                                runCatching {
                                    java.nio.file.Files.createSymbolicLink(
                                        entryFile.toPath(),
                                        java.nio.file.Paths.get(entry.linkName),
                                    )
                                }
                            }
                            else -> {
                                entryFile.parentFile?.mkdirs()
                                FileOutputStream(entryFile).use { out -> tar.copyTo(out) }
                                // Preserve the executable bit at minimum.
                                if ((entry.mode and 0x40) != 0) entryFile.setExecutable(true)
                            }
                        }
                        n++
                        if (n % 200L == 0L) onProgress(n)
                        entry = tar.nextEntry
                    }
                    onProgress(n)
                }
            }
        }
    }

    private fun verifyRootfsArchive(tarball: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        tarball.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(ROOTFS_SHA256, ignoreCase = true)) {
            tarball.delete()
            throw IOException("rootfs integrity check failed")
        }
    }

    private fun isDebuggable(): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Copies ig_playwright.py + scrape_posts.py from APK assets to /opt/scraper inside the rootfs. */
    private fun stagePayload(rootfsDir: File) {
        val target = File(rootfsDir, "opt/scraper").apply { mkdirs() }
        listOf("ig_playwright.py", "scrape_posts.py").forEach { name ->
            ctx.assets.open("scraper/$name").use { input ->
                FileOutputStream(File(target, name)).use { input.copyTo(it) }
            }
        }
    }

    companion object {
        // For local emulator testing: 10.0.2.2 maps to host loopback. Run a local
        // HTTP server in mobile/rootfs/out/ on port 8765 (see mobile/scripts/serve-rootfs.sh).
        // For production: replace with a GitHub Release asset URL (https://).
        const val ROOTFS_VERSION = "v2"
        const val ROOTFS_ARCHIVE_NAME =
            "rootfs-debian-bookworm-slim-aarch64-$ROOTFS_VERSION.tar.xz"
        private const val ROOTFS_SHA256 =
            "dbcd9091f6784d33947ca2cd32c17318ddc5142cf7d64b90e7117967423a77dc"
        private const val ROOTFS_ASSET_DIR = "rootfs"
        const val ROOTFS_URL =
            "http://10.0.2.2:8765/$ROOTFS_ARCHIVE_NAME"
    }
}
