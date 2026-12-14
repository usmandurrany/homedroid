package dev.homedroid

/**
 * ext4 USB drives on a rooted phone ([RootDrives]). Android only mounts FAT and exFAT drives;
 * ext4 keeps Linux permissions and real hard links (Sonarr and Radarr import downloads as hard
 * links instead of copies), so root mode can mount ext4 partitions of USB disks itself, under
 * [BASE]/<filesystem UUID>, and offer them as storage volumes.
 *
 * Only disks attached over USB are considered: phones with UFS storage also name their
 * internal disks sda, sdb, ..., and those are never touched. A partition something else already
 * mounted is skipped. Each mount gets the app's own SELinux file context, so Homedroid can use
 * it like its private storage, and a Homedroid folder owned by the app at its top.
 *
 * Pure text so it is tested with a real shell against fake sysfs trees (RootDrivesCoreTest);
 * HD_SYS, HD_BLKID, HD_MOUNT and HD_MOUNTS exist for those tests.
 */
object RootDrivesCore {
    const val BASE = "/mnt/homedroid-drives"

    data class Drive(val dir: String, val label: String)

    /**
     * The SELinux file context matching an app process context: app processes run as
     * u:r:untrusted_app:s0:c123,c256,... and own files labelled u:object_r:app_data_file:s0:c123,...
     */
    fun fileContext(processContext: String): String? {
        val parts = processContext.trim().trimEnd('\u0000').split(':')
        if (parts.size < 4 || parts[1] != "r") return null
        val level = parts.drop(3).joinToString(":")
        if (!LEVEL.matches(level)) return null
        return "${parts[0]}:object_r:app_data_file:$level"
    }

    /** "mounted|<dir>|<label>" lines from the script. */
    fun parse(output: String): List<Drive> = output.lineSequence().mapNotNull { line ->
        val f = line.trim().split('|')
        if (f.size >= 3 && f[0] == "mounted" && f[1].startsWith("$BASE/")) Drive(f[1], f[2]) else null
    }.toList()

    fun mountScript(uid: Int, gid: Int, context: String?): String {
        require(uid > 0 && gid > 0)
        require(context == null || CONTEXT.matches(context)) { "odd SELinux context $context" }
        val ctx = context?.let { ",context=\\\"$it\\\"" } ?: ""
        return """
            |#!/system/bin/sh
            |# Written by Homedroid; see RootDrivesCore.kt.
            |sys=${'$'}{HD_SYS:-}
            |blkid=${'$'}{HD_BLKID:-blkid}
            |mnt=${'$'}{HD_MOUNT:-mount}
            |mounts=$(cat "${'$'}{HD_MOUNTS:-/proc/mounts}" 2>/dev/null)
            |base=${'$'}sys$BASE
            |for disk in ${'$'}sys/sys/block/sd*; do
            |	[ -e "${'$'}disk" ] || continue
            |	case $(readlink -f "${'$'}disk") in */usb*) ;; *) continue ;; esac
            |	name=${'$'}{disk##*/}
            |	parts=
            |	for part in "${'$'}disk"/"${'$'}name"*; do [ -d "${'$'}part" ] && parts="${'$'}parts ${'$'}{part##*/}"; done
            |	[ -n "${'$'}parts" ] || parts=${'$'}name
            |	for p in ${'$'}parts; do
            |		dev=${'$'}sys/dev/block/${'$'}p
            |		info=$(${'$'}blkid "${'$'}dev" 2>/dev/null)
            |		case ${'$'}info in *'TYPE="ext4"'*) ;; *) continue ;; esac
            |		uuid=${'$'}{info#*' UUID="'}; uuid=${'$'}{uuid%%'"'*}
            |		case ${'$'}info in *' UUID="'*) ;; *) uuid=${'$'}p ;; esac
            |		case ${'$'}uuid in ''|*[!A-Za-z0-9-]*) uuid=${'$'}p ;; esac
            |		label=
            |		case ${'$'}info in *' LABEL="'*) label=${'$'}{info#*' LABEL="'}; label=${'$'}{label%%'"'*} ;; esac
            |		label=$(printf '%s' "${'$'}label" | tr -d '|\n')
            |		dir=${'$'}base/${'$'}uuid
            |		case "${'$'}mounts" in
            |		*" $BASE/${'$'}uuid "*) echo "mounted|$BASE/${'$'}uuid|${'$'}label"; continue ;;
            |		*"/dev/block/${'$'}p "*) continue ;;
            |		esac
            |		mkdir -p "${'$'}dir" || continue
            |		if ! ${'$'}mnt -t ext4 -o noatime,nosuid,nodev$ctx "${'$'}dev" "${'$'}dir"; then
            |			rmdir "${'$'}dir" 2>/dev/null
            |			echo "failed|${'$'}dev"
            |			continue
            |		fi
            |		mkdir -p "${'$'}dir/Homedroid" && chown $uid:$gid "${'$'}dir/Homedroid" && chmod 0770 "${'$'}dir/Homedroid"
            |		echo "mounted|$BASE/${'$'}uuid|${'$'}label"
            |	done
            |done
            |""".trimMargin()
    }

    /** Unmounts every drive under [BASE] (switching the feature off). */
    fun unmountScript(): String = """
        |#!/system/bin/sh
        |for d in $BASE/*; do
        |	[ -d "${'$'}d" ] || continue
        |	umount "${'$'}d" 2>/dev/null || umount -l "${'$'}d" 2>/dev/null
        |	rmdir "${'$'}d" 2>/dev/null
        |done
        |""".trimMargin()

    private val LEVEL = Regex("""s0(:c\d{1,4}(,c\d{1,4}){0,7})?""")
    private val CONTEXT = Regex("""u:object_r:app_data_file:s0(:c\d{1,4}(,c\d{1,4}){0,7})?""")
}
