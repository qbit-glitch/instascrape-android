package com.instaloader.mobile.runtime

import android.content.Context
import com.instaloader.mobile.data.JobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Events emitted by the scraper subprocess. Parsed from the existing free-form stderr
 * that ig_playwright.py prints (`[scrape] ...`, `[N/M] shortcode`, `  saved <file>`).
 *
 * For higher fidelity, ig_playwright.py can be extended with a `--json-progress` flag that
 * emits one JSON event per milestone — see plan's optional polish list.
 */
sealed class ScrapeEvent {
    data class Started(val profile: String, val maxPosts: Int) : ScrapeEvent()
    data class Log(val line: String) : ScrapeEvent()
    data class PostsFound(val count: Int) : ScrapeEvent()
    data class PostStarted(val index: Int, val total: Int, val shortcode: String) : ScrapeEvent()
    data class MediaSaved(val filename: String) : ScrapeEvent()
    data class AuthExpired(val message: String) : ScrapeEvent()
    data object Cancelled : ScrapeEvent()
    data class Failed(val message: String) : ScrapeEvent()
    data class Completed(val exitCode: Int) : ScrapeEvent()
}

/**
 * Spawns `python3 ig_playwright.py scrape <user> ...` inside the rootfs and parses its output.
 */
class ScraperRunner(private val ctx: Context) {

    private val proot = ProotLauncher(ctx)
    private val session = SessionManager(ctx)

    fun runScrape(
        profile: String,
        maxPosts: Int,
        postDelayMs: Int = JobStore.DEFAULT_POST_DELAY_MS,
        reelsOnly: Boolean = false,
        outputBindHost: String? = null,   // host path that should appear as /host_out inside chroot
    ): Flow<ScrapeEvent> = channelFlow {
        var currentProc: Process? = null
        val runTmpDir = File(ctx.cacheDir, "t").apply {
            deleteRecursively()
            mkdirs()
            setOwnerOnlyDir(this)
        }
        val stateFile = File(runTmpDir, "state.json")

        suspend fun runProcess(proc: Process, parseScraperOutput: Boolean): Int {
            currentProc = proc
            val stderrJob = launch(Dispatchers.IO) {
                try {
                    BufferedReader(InputStreamReader(proc.errorStream)).useLines { lines ->
                        for (line in lines) {
                            val safeLine = redactSecrets(line)
                            val event = if (parseScraperOutput) parseLine(safeLine) else ScrapeEvent.Log(safeLine)
                            event?.let { trySend(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // Process cancellation closes the pipe while the reader is blocked.
                }
            }
            val stdoutJob = launch(Dispatchers.IO) {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                        for (line in lines) trySend(ScrapeEvent.Log(redactSecrets(line)))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // Process cancellation closes the pipe while the reader is blocked.
                }
            }
            return try {
                val code = withContext(Dispatchers.IO) {
                    var exitCode = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (proc.waitFor(250, TimeUnit.MILLISECONDS)) {
                            exitCode = proc.exitValue()
                            break
                        }
                    }
                    exitCode
                }
                stderrJob.join()
                stdoutJob.join()
                code
            } finally {
                terminateProcess(proc)
                stderrJob.cancelAndJoin()
                stdoutJob.cancelAndJoin()
                if (currentProc === proc) currentProc = null
            }
        }

        try {
            stageScraperPayload()

            if (!chromiumInstalled()) {
                trySend(ScrapeEvent.Log("[setup] Installing Playwright Chromium. This runs once."))
                val installCode = runProcess(
                    proot.processBuilder(
                        command = "/usr/bin/python3",
                        args = listOf("-m", "playwright", "install", "chromium"),
                        workdir = "/opt/scraper",
                        tmpDir = runTmpDir,
                    ).start(),
                    parseScraperOutput = false,
                )
                if (installCode != 0) {
                    trySend(ScrapeEvent.Failed("Playwright Chromium install failed with exit $installCode"))
                    trySend(ScrapeEvent.Completed(installCode))
                    return@channelFlow
                }
                trySend(ScrapeEvent.Log("[setup] Playwright Chromium installed."))
            }

            if (!session.materializeStateJsonForScraper(stateFile)) {
                trySend(ScrapeEvent.AuthExpired("Instagram session expired. Log in again."))
                trySend(ScrapeEvent.Completed(2))
                return@channelFlow
            }

            val safePostDelayMs = JobStore.sanitizePostDelayMs(postDelayMs)
            val args = mutableListOf(
                "/opt/scraper/ig_playwright.py", "scrape", profile,
                "--state", "/tmp/state.json",
                "--out", outputBindHost?.let { "/host_out" } ?: "/opt/scraper/images",
                "--max-posts", maxPosts.toString(),
                "--delay", "0.4",
                "--post-delay-ms", safePostDelayMs.toString(),
            )
            if (reelsOnly) args += "--reels-only"

            val binds = buildList {
                if (outputBindHost != null) add(outputBindHost to "/host_out")
            }

            val scrapeCode = runProcess(
                proot.processBuilder(
                    command = "/usr/bin/python3",
                    args = args,
                    binds = binds,
                    workdir = "/opt/scraper",
                    tmpDir = runTmpDir,
                ).start(),
                parseScraperOutput = true,
            )
            trySend(ScrapeEvent.Completed(scrapeCode))
        } finally {
            currentProc?.let { terminateProcess(it) }
            killRunningScrapers()
            session.deletePlaintextState()
            runTmpDir.deleteRecursively()
        }
    }.flowOn(Dispatchers.IO)

    private fun chromiumInstalled(): Boolean {
        if (File(Paths.rootfsDir(ctx), "usr/bin/chromium").exists()) return true
        val browsersDir = File(Paths.rootfsDir(ctx), "opt/playwright-browsers")
        if (!browsersDir.isDirectory) return false
        return browsersDir.walkTopDown().any {
            it.isFile && it.name == "chrome" && it.path.contains("chrome-linux")
        }
    }

    private fun stageScraperPayload() {
        val target = File(Paths.rootfsDir(ctx), "opt/scraper").apply { mkdirs() }
        listOf("ig_playwright.py", "scrape_posts.py").forEach { name ->
            ctx.assets.open("scraper/$name").use { input ->
                File(target, name).outputStream().use { input.copyTo(it) }
            }
        }
    }

    private fun parseLine(line: String): ScrapeEvent? {
        // Examples:
        //   [scrape] found 69 posts
        //   [scrape] grid: 69 posts
        //   [scrape] merged: 90 unique posts
        //   [scrape] --reels-only: filtered to 22 reels
        //   [12/22] DUNis_bD6An
        //     saved DUNis_bD6An_01_<...>.jpg  (300 KB)
        AUTH_RE.find(line)?.let { return ScrapeEvent.AuthExpired(line) }
        FOUND_RE.find(line)?.let { return ScrapeEvent.PostsFound(it.groupValues[1].toInt()) }
        GRID_RE.find(line)?.let { return ScrapeEvent.PostsFound(it.groupValues[1].toInt()) }
        MERGED_RE.find(line)?.let { return ScrapeEvent.PostsFound(it.groupValues[1].toInt()) }
        REELS_RE.find(line)?.let { return ScrapeEvent.PostsFound(it.groupValues[1].toInt()) }
        START_RE.find(line)?.let {
            return ScrapeEvent.PostStarted(
                index = it.groupValues[1].toInt(),
                total = it.groupValues[2].toInt(),
                shortcode = it.groupValues[3],
            )
        }
        SAVED_RE.find(line)?.let { return ScrapeEvent.MediaSaved(it.groupValues[1].trim()) }
        FAIL_RE.find(line)?.let { return ScrapeEvent.Failed(it.groupValues[1]) }
        if (line.isNotBlank()) return ScrapeEvent.Log(line)
        return null
    }

    private fun redactSecrets(line: String): String {
        var redacted = line
        for (pattern in SECRET_PATTERNS) {
            redacted = pattern.replace(redacted) { match ->
                "${match.groupValues[1]}<redacted>"
            }
        }
        return redacted
    }

    private fun terminateProcess(proc: Process) {
        runCatching {
            if (proc.isAlive) proc.destroy()
        }
        if (proc.isAlive) {
            runCatching { Thread.sleep(PROCESS_TERM_GRACE_MS) }
            runCatching {
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
    }

    private fun killRunningScrapers() {
        killRunningScrapers(ctx)
    }

    private fun setOwnerOnlyDir(dir: File) {
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
    }

    companion object {
        const val CANCEL_EXIT_CODE = 130

        private val FOUND_RE = Regex("""\[scrape\] found (\d+) posts""")
        private val GRID_RE = Regex("""\[scrape\] grid: (\d+) posts""")
        private val MERGED_RE = Regex("""\[scrape\] merged: (\d+) unique posts""")
        private val REELS_RE = Regex("""--reels-only: (?:filtered to|found) (\d+) reels""")
        private val START_RE = Regex("""\[(\d+)/(\d+)\] (\S+)""")
        private val SAVED_RE = Regex("""\s*saved (.+\.(?:jpg|png|mp4|webp))""")
        private val FAIL_RE = Regex("""(?:ERROR|FAIL)[:\s]+(.+)""")
        private val AUTH_RE = Regex(
            """(?i)(missing session state|login required|session login|no posts found|accounts/login|challenge_required|checkpoint_required)""",
        )
        private val SECRET_PATTERNS = listOf(
            Regex("""(?i)\b(sessionid\s*[=:]\s*)([^;\s,"'}]+)"""),
            Regex("""(?i)\b(csrftoken\s*[=:]\s*)([^;\s,"'}]+)"""),
            Regex("""(?i)\b(ds_user_id\s*[=:]\s*)([^;\s,"'}]+)"""),
            Regex("""(?i)\b(authorization\s*[=:]\s*)([^;\s,"'}]+)"""),
            Regex("""(?i)("name"\s*:\s*"(?:sessionid|csrftoken|ds_user_id)"\s*,\s*"value"\s*:\s*")([^"]+)"""),
        )
        private const val PROCESS_TERM_GRACE_MS = 500L
        private val SCRAPER_PROCESS_PATTERNS = listOf(
            "ig_playwright.py",
            "playwright_chromiumdev_profile",
            "chromium",
            "chrome",
            "python3",
            "libproot.so",
        )

        fun killRunningScrapers(ctx: Context) {
            runCatching { killBySignal("TERM") }
            runCatching { Thread.sleep(PROCESS_TERM_GRACE_MS) }
            runCatching { killBySignal("KILL") }
            SessionManager(ctx).deletePlaintextState()
            deleteStaleRunTemps(ctx)
        }

        fun deleteStaleRunTemps(ctx: Context) {
            Paths.scraperTmpBaseDir(ctx)
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && it.name.startsWith("run-") }
                .forEach { it.deleteRecursively() }
        }

        private fun killBySignal(signal: String) {
            for (pattern in SCRAPER_PROCESS_PATTERNS) {
                runCatching {
                    ProcessBuilder("/system/bin/pkill", "-$signal", "-f", pattern)
                        .redirectErrorStream(true)
                        .start()
                        .waitFor(1, TimeUnit.SECONDS)
                }
            }
        }
    }
}
