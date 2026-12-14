package dev.homedroid

/**
 * Pure logic for root mode ([RootMode]): on a rooted phone, daemons run in a real chroot set up
 * by the hdroot launcher (native/hdroot/hdroot.c) instead of under proot. No Android imports, so
 * it is tested directly on the JVM (RootModeCoreTest).
 */
object RootModeCore {
    /** Android's media_rw group: owns raw removable volumes under /mnt/media_rw. */
    const val MEDIA_RW_GID = 1023

    /** OOM score for root-mode daemons: the phone's low-memory killer takes ordinary apps first. */
    const val DAEMON_OOM_SCORE = -500

    const val RAW_VOLUMES = "/mnt/media_rw"

    /** Quotes [arg] for a POSIX shell (su -c hands its command to one). */
    fun shellQuote(arg: String): String =
        if (arg.isNotEmpty() && arg.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in SAFE }) arg
        else "'" + arg.replace("'", "'\\''") + "'"

    /** One shell command line that runs [argv] exactly, word for word. */
    fun shellLine(argv: List<String>): String = argv.joinToString(" ") { shellQuote(it) }

    /** Command to run [argv] as root through su. */
    fun suCommand(argv: List<String>, su: String = "su"): List<String> = listOf(su, "-c", "exec " + shellLine(argv))

    /** True when `id` output (run through su) shows root. */
    fun isRootId(output: String): Boolean = Regex("""(^|\s)uid=0\(""").containsMatchIn(output)

    /** Supplementary group ids from /proc/self/status ("Groups:\t3003 9997 ..."). */
    fun parseGroups(status: String): List<Int> =
        status.lineSequence().firstOrNull { it.startsWith("Groups:") }
            ?.removePrefix("Groups:")?.trim()?.split(Regex("""\s+"""))
            ?.mapNotNull { it.toIntOrNull() }.orEmpty()

    /** Real uid from /proc/<pid>/status, or null. */
    fun parseUid(status: String): Int? =
        status.lineSequence().firstOrNull { it.startsWith("Uid:") }
            ?.removePrefix("Uid:")?.trim()?.split(Regex("""\s+"""))?.firstOrNull()?.toIntOrNull()

    /** The groups a daemon keeps: the app's own (network access depends on them) plus media_rw. */
    fun daemonGroups(appGroups: List<Int>, gid: Int): List<Int> =
        (appGroups + MEDIA_RW_GID).filter { it > 0 && it != gid }.distinct()

    /**
     * The path a daemon should bind for [path] on the host. Removable volumes appear to apps at
     * /storage/<id> through Android's FUSE layer; root reaches the same files directly at
     * /mnt/media_rw/<id>, which skips FUSE on every read and write. Internal storage
     * (/storage/emulated) stays on FUSE: files written beneath it directly would be owned by the
     * app, and the phone's media provider could then no longer manage them.
     */
    fun rawPath(path: String, rawVolumes: Set<String>): String {
        if (!path.startsWith("/storage/")) return path
        val rest = path.removePrefix("/storage/")
        val vol = rest.substringBefore('/')
        if (vol.isEmpty() || vol == "emulated" || vol == "self" || vol !in rawVolumes) return path
        return RAW_VOLUMES + "/" + rest
    }

    /** Names listed by `ls /mnt/media_rw`, keeping only plausible volume ids. */
    fun parseVolumes(ls: String): Set<String> =
        ls.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && VOLUME.matches(it) }.toSet()

    /** Arguments for the hdroot launcher; [binds] are host path to guest path. */
    fun launcherArgs(
        exe: String,
        rootfs: String,
        workdir: String,
        uid: Int,
        gid: Int,
        groups: List<Int>,
        pidFile: String,
        binds: List<Pair<String, String>>,
        argv: List<String>,
        oom: Int = DAEMON_OOM_SCORE,
        caps: List<String> = emptyList(),
    ): List<String> = buildList {
        add(exe)
        addAll(listOf("--root", rootfs, "--workdir", workdir, "--uid", "$uid", "--gid", "$gid"))
        if (groups.isNotEmpty()) addAll(listOf("--groups", groups.joinToString(",")))
        addAll(listOf("--pidfile", pidFile, "--oom", "$oom"))
        if (caps.isNotEmpty()) {
            require(caps.all { it in LAUNCHER_CAPS }) { "unknown capability in $caps" }
            addAll(listOf("--caps", caps.joinToString(",")))
        }
        for ((host, guest) in binds) {
            require(':' !in host && ':' !in guest) { "bind paths can't contain ':' ($host:$guest)" }
            addAll(listOf("--bind", if (host == guest) host else "$host:$guest"))
        }
        add("--")
        addAll(argv)
    }

    /**
     * Whether a daemon runs in root mode. System V IPC (PostgreSQL) stays on proot, which
     * emulates it; Android kernels don't have it.
     */
    fun usesRoot(enabled: Boolean, granted: Boolean, launcherPresent: Boolean, sysvipc: Boolean): Boolean =
        enabled && granted && launcherPresent && !sysvipc

    /** The process group in a pidfile written by hdroot, if it is a sane pid. */
    fun parsePid(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it > 1 }

    /**
     * Start time of a process, in clock ticks after boot, from /proc/<pid>/stat (field 22). The
     * command name in parentheses may itself contain spaces and parentheses.
     */
    fun parseStartTicks(stat: String): Long? {
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        return stat.substring(close + 1).trim().split(' ').getOrNull(19)?.toLongOrNull()
    }

    /**
     * Whether a pid read from a pidfile still names the process that wrote it. A process that
     * started after the file was written is an unrelated one that reused the pid. Times are
     * milliseconds after boot; [slackMs] covers clock-tick rounding.
     */
    fun pidStillOwnsFile(processStartMs: Long, fileWrittenMs: Long, slackMs: Long = 2_000): Boolean =
        processStartMs <= fileWrittenMs + slackMs

    /** Capabilities hdroot can keep for a daemon (see --caps in hdroot.c). */
    val LAUNCHER_CAPS = setOf("dac_override", "net_admin", "net_raw", "net_bind_service", "sys_nice")

    private const val SAFE = "@%+=:,./-_"
    private val VOLUME = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{0,63}""")
}
