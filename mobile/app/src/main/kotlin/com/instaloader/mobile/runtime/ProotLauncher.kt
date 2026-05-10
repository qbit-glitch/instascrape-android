package com.instaloader.mobile.runtime

import android.content.Context
import android.net.ConnectivityManager
import java.io.File

/**
 * Builds and runs PRoot subprocess command lines.
 *
 * The packaged binary lives at applicationInfo.nativeLibraryDir/libproot.so (Android renames
 * native libs to libfoo.so for installer scanning, but the file is a normal ELF executable).
 */
class ProotLauncher(private val ctx: Context) {

    private val rootfs: File by lazy { Paths.rootfsDir(ctx) }
    private val proot: File by lazy {
        Paths.prootBinary(ctx).also {
            if (!it.exists()) error("PRoot binary missing at ${it.absolutePath} — bundle as jniLibs/arm64-v8a/proot")
            if (!it.canExecute()) it.setExecutable(true, false)
        }
    }

    /**
     * Builds the argv list that enters the rootfs and runs the given command + args.
     *
     * @param command Path inside the rootfs (e.g. "/usr/bin/python3").
     * @param args    Args passed to the command.
     * @param binds   Extra (host:guest) bind-mounts to expose host paths inside the chroot.
     * @param workdir cwd inside the chroot.
     */
    fun argv(
        command: String,
        args: List<String> = emptyList(),
        binds: List<Pair<String, String>> = emptyList(),
        workdir: String = "/",
        tmpDir: File = ctx.cacheDir,
    ): List<String> {
        val out = mutableListOf<String>()
        out += proot.absolutePath
        out += listOf("-r", rootfs.absolutePath)
        out += listOf("-w", workdir)
        // Standard binds Chromium / Python need.
        out += listOf("-b", "/proc")
        out += listOf("-b", "/sys")
        out += listOf("-b", "/dev")
        out += listOf("-b", "/dev/urandom")
        // /tmp inside chroot maps to a caller-scoped app cache directory.
        out += listOf("-b", "${tmpDir.absolutePath}:/tmp")
        // Caller-supplied binds (e.g. SAF-staged output dir).
        for ((host, guest) in binds) {
            out += listOf("-b", "$host:$guest")
        }
        // -0 = run as fake-root so apt/pip/etc. don't whine about uid.
        out += "-0"
        out += command
        out += args
        return out
    }

    /** Convenience: build a ProcessBuilder with sane env for the chroot. */
    fun processBuilder(
        command: String,
        args: List<String> = emptyList(),
        binds: List<Pair<String, String>> = emptyList(),
        workdir: String = "/",
        extraEnv: Map<String, String> = emptyMap(),
        tmpDir: File = ctx.cacheDir,
    ): ProcessBuilder {
        ensureRootfsDns()
        tmpDir.mkdirs()
        val pb = ProcessBuilder(argv(command, args, binds, workdir, tmpDir))
        pb.redirectErrorStream(false)
        val env = pb.environment()
        env["HOME"] = "/root"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["TERM"] = "xterm"
        env["LC_ALL"] = "C.UTF-8"
        env["PROOT_TMP_DIR"] = tmpDir.absolutePath
        env["TMPDIR"] = "/tmp"
        env["TMP"] = "/tmp"
        env["TEMP"] = "/tmp"
        // PRoot loads libtalloc.so.2 at startup; we materialized it under runtimeLibDir.
        val runtimeLibs = RuntimePrep.materializeRuntimeLibs(ctx)
        val nativeLib = ctx.applicationInfo.nativeLibraryDir
        env["LD_LIBRARY_PATH"] = "${runtimeLibs.absolutePath}:$nativeLib"
        File(runtimeLibs, "loader")
            .takeIf { it.exists() && it.canExecute() }
            ?.let { env["PROOT_LOADER"] = it.absolutePath }
        // Tell Playwright where it cached Chromium inside the chroot, so it doesn't re-download.
        env["PLAYWRIGHT_BROWSERS_PATH"] = "/opt/playwright-browsers"
        env["PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH"] = "/usr/bin/chromium"
        extraEnv.forEach { (k, v) -> env[k] = v }
        return pb
    }

    private fun ensureRootfsDns() {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val dnsServers = cm
            ?.getLinkProperties(cm.activeNetwork)
            ?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?.filter { it.isNotBlank() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("8.8.8.8", "1.1.1.1")

        val content = buildString {
            dnsServers.forEach { append("nameserver ").append(it).append('\n') }
            append("options timeout:2 attempts:3\n")
        }
        val resolv = File(rootfs, "etc/resolv.conf")
        resolv.parentFile?.mkdirs()
        if (!resolv.exists() || resolv.readText() != content) {
            resolv.writeText(content)
        }
    }
}
