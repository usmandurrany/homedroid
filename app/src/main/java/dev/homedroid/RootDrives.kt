package dev.homedroid

import android.content.Context
import android.os.Process
import java.io.File

/**
 * Mounts ext4 USB drives in root mode and offers them as storage volumes ([RootDrivesCore]).
 *
 * The mount happens in the phone's global mount namespace (through nsenter, where the phone
 * has it), which root-mode daemons see. If Homedroid's own process doesn't see it there, the
 * drive is mounted into Homedroid's namespace as well. Runs on the server's worker thread at
 * start and when the setting changes; a drive plugged in later shows up on the next start.
 */
object RootDrives {
    @Volatile var drives: List<RootDrivesCore.Drive> = emptyList(); private set

    /** Mounts every ext4 USB drive found (blocking: never on the main thread). */
    fun refresh(ctx: Context, cfg: Config, paths: Paths) {
        if (!cfg.rootDrives || !RootMode.active(cfg, paths)) {
            drives = emptyList()
            return
        }
        val (uid, gid, _) = RootMode.identity()
        val context = runCatching { RootDrivesCore.fileContext(File("/proc/self/attr/current").readText()) }.getOrNull()
        val script = File(RootMode.pidDir(paths), "drives.sh")
        script.writeText(RootDrivesCore.mountScript(uid, gid, context))
        var found = RootDrivesCore.parse(inNamespace(1, script))
        if (found.any { !File(it.dir).isDirectory }) {
            inNamespace(Process.myPid(), script)
            found = found.filter { File(it.dir).isDirectory }
        }
        drives = found
        if (found.isNotEmpty()) Jobs.line("Root mode: ext4 drives mounted: ${found.joinToString { it.dir }}")
    }

    /** Unmounts them again (the setting switched off). */
    fun unmountAll(paths: Paths) {
        val script = File(RootMode.pidDir(paths), "drives-off.sh")
        script.writeText(RootDrivesCore.unmountScript())
        inNamespace(1, script)
        inNamespace(Process.myPid(), script)
        drives = emptyList()
    }

    /** The mounted drives as storage volumes, for [Storage.volumes]. */
    fun volumes(ctx: Context): List<Volume> = drives.filter { File(it.dir).isDirectory }.map {
        val label = if (it.label.isEmpty()) ctx.getString(R.string.storage_ext4_drive)
        else ctx.getString(R.string.storage_ext4_drive_named, it.label)
        Volume(label, File(it.dir), removable = true, appDir = null, appDirOnly = false)
    }

    /** Runs [script] as root inside [pid]'s mount namespace and returns its output. */
    private fun inNamespace(pid: Int, script: File): String = RootMode.capture(
        listOf(
            "/system/bin/sh", "-c",
            "if command -v nsenter >/dev/null 2>&1; then exec nsenter -t \"\$1\" -m -- /system/bin/sh \"\$2\"; " +
                "else exec /system/bin/sh \"\$2\"; fi",
            "drives", "$pid", script.path,
        ),
    )
}
