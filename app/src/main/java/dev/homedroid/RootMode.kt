package dev.homedroid

import android.os.SystemClock
import android.system.Os
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Root mode: on a rooted phone (Magisk, KernelSU, APatch or anything else that provides `su`),
 * Alpine apps and container images run in a real chroot set up by the hdroot launcher instead of
 * under proot. They still run as the app's own user, so files, logs and process control work
 * exactly as before; root is used only to build each daemon's mounts. See [RootModeCore] and
 * native/hdroot/hdroot.c.
 *
 * Off by default and opt-in from Settings. If `su` is missing or refused, everything keeps
 * running under proot.
 */
object RootMode {
    @Volatile private var granted: Boolean? = null

    /** Removable volumes root can reach under /mnt/media_rw, from the last successful probe. */
    @Volatile var rawVolumes: Set<String> = emptySet(); private set

    /** The su binary found at the last probe. */
    @Volatile private var su: String = "su"

    /** Whether the last probe got root; false before any probe in this process. */
    val isGranted: Boolean get() = granted == true

    fun launcher(paths: Paths) = File(paths.exe("hdroot"))

    fun pidDir(paths: Paths) = File(paths.root, "run/root").also { it.mkdirs() }

    /** Whether new daemons should start through hdroot (System V IPC ones stay on proot). */
    fun active(cfg: Config, paths: Paths, sysvipc: Boolean = false): Boolean =
        RootModeCore.usesRoot(cfg.rootMode, isGranted, launcher(paths).exists(), sysvipc)

    /**
     * Asks for root (the root manager may show a prompt the first time) and remembers the
     * answer for this process. Blocks for up to [timeoutMs]: never call it on the main thread.
     */
    fun probe(timeoutMs: Long = 20_000): Boolean {
        su = SU_PATHS.firstOrNull { File(it).exists() } ?: "su"
        val ok = try {
            val p = ProcessBuilder(su, "-c", "id; echo $MARK; ls $RAW 2>/dev/null")
                .redirectErrorStream(true).start()
            p.outputStream.close()
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                false
            } else {
                val out = p.inputStream.bufferedReader().readText()
                val id = out.substringBefore(MARK)
                if (p.exitValue() == 0 && RootModeCore.isRootId(id)) {
                    rawVolumes = RootModeCore.parseVolumes(out.substringAfter(MARK, ""))
                    true
                } else false
            }
        } catch (_: IOException) {
            false // no su binary at all
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        granted = ok
        return ok
    }

    /** Runs [argv] as root and returns its exit code, or -1 if that wasn't possible. */
    fun run(argv: List<String>, timeoutMs: Long = 15_000): Int = try {
        val p = ProcessBuilder(RootModeCore.suCommand(argv, su)).redirectErrorStream(true).start()
        p.outputStream.close()
        Thread { runCatching { p.inputStream.readBytes() } }.apply { isDaemon = true; start() }
        if (p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) p.exitValue() else { p.destroyForcibly(); -1 }
    } catch (_: Exception) {
        -1
    }

    /** Runs [argv] as root and returns its output ("" if that wasn't possible). */
    fun capture(argv: List<String>, timeoutMs: Long = 60_000): String = try {
        val p = ProcessBuilder(RootModeCore.suCommand(argv, su)).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = StringBuilder()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { synchronized(out) { out.appendLine(it) } } } }
            .apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        reader.join(1000)
        synchronized(out) { out.toString() }
    } catch (_: Exception) {
        ""
    }

    /**
     * Exempts the app from Doze and battery optimisation from the root side, so the phone can't
     * quietly put the server to sleep. Same effect as the "Allow background" setting, done for
     * the user.
     */
    fun allowBackground(packageName: String): Boolean =
        run(listOf("/system/bin/dumpsys", "deviceidle", "whitelist", "+$packageName")) == 0

    /** Command that starts [argv] (hdroot launcher arguments) through su. */
    fun command(argv: List<String>): List<String> = RootModeCore.suCommand(argv, su)

    /** The app's uid, gid and the supplementary groups daemons keep. */
    fun identity(): Triple<Int, Int, List<Int>> {
        val gid = Os.getgid()
        val status = runCatching { File("/proc/self/status").readText() }.getOrDefault("")
        return Triple(Os.getuid(), gid, RootModeCore.daemonGroups(RootModeCore.parseGroups(status), gid))
    }

    /**
     * The process group a root-mode daemon recorded in [pidFile], if it is still running as this
     * app's user and is the same process that wrote the file (not a later one reusing the pid).
     */
    fun groupFromPidFile(pidFile: File): Int? {
        if (!pidFile.isFile) return null
        val pid = RootModeCore.parsePid(runCatching { pidFile.readText() }.getOrDefault("")) ?: return null
        val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull() ?: return null
        if (RootModeCore.parseUid(status) != Os.getuid()) return null
        val ticks = runCatching { RootModeCore.parseStartTicks(File("/proc/$pid/stat").readText()) }.getOrNull() ?: return null
        val hz = runCatching { Os.sysconf(android.system.OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
        val startedMs = ticks * 1000 / hz
        val writtenMs = pidFile.lastModified() - (System.currentTimeMillis() - SystemClock.elapsedRealtime())
        return pid.takeIf { RootModeCore.pidStillOwnsFile(startedMs, writtenMs) }
    }

    /**
     * The charge-limit and heat-control daemon ([RootPowerCore]), or null when neither is on or
     * root mode isn't active. It runs through hdroot as the app's user with only
     * CAP_DAC_OVERRIDE, so Homedroid can stop it like any other daemon, and it puts charging
     * and CPU speeds back as it exits.
     */
    fun powerSpec(cfg: Config, paths: Paths): Spec? {
        if (!active(cfg, paths) || !(cfg.rootChargeLimit || cfg.rootHeatControl)) return null
        val settings = runCatching {
            RootPowerCore.Settings(
                charge = cfg.rootChargeLimit, stop = cfg.rootChargeStop, resume = cfg.rootChargeResume,
                heat = cfg.rootHeatControl,
            )
        }.getOrElse { RootPowerCore.Settings(charge = cfg.rootChargeLimit, heat = cfg.rootHeatControl) }
        val script = File(pidDir(paths), "power.sh")
        val text = RootPowerCore.script(settings)
        if (!script.isFile || script.readText() != text) script.writeText(text)
        val (uid, gid, groups) = identity()
        val pidFile = File(pidDir(paths), "power.pid")
        val args = RootModeCore.launcherArgs(
            exe = launcher(paths).path, rootfs = "/", workdir = "/", uid = uid, gid = gid, groups = groups,
            pidFile = pidFile.path, binds = emptyList(), argv = listOf("/system/bin/sh", script.path),
            caps = listOf("dac_override"),
        )
        return Spec("root-power", command(args), emptyMap(), pidFile = pidFile)
    }

    private const val RAW = RootModeCore.RAW_VOLUMES
    private const val MARK = "--homedroid-volumes--"
    private val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su", "/su/bin/su")
}
