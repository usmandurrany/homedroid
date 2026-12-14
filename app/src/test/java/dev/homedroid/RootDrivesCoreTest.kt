package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Runs the generated mount script with a real shell against fake sysfs, blkid and mount. */
class RootDrivesCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var sys: File
    private lateinit var log: File
    private lateinit var mounts: File
    private val blkidAnswers = mutableMapOf<String, String>()

    @Before fun setUp() {
        sys = tmp.newFolder("sysroot")
        log = File(tmp.root, "mount.log")
        mounts = File(tmp.root, "mounts").apply { writeText("/dev/block/dm-5 /data f2fs rw 0 0\n") }
    }

    /** A disk under /sys/block whose real path does or doesn't go through a USB controller. */
    private fun disk(name: String, usb: Boolean, vararg partitions: String) {
        val real = File(tmp.root, "devices/platform/soc/" + (if (usb) "xhci/usb1/1-1/host0/" else "ufshc/host0/") + "block/$name")
        real.mkdirs()
        for (p in partitions) File(real, p).mkdirs()
        File(sys, "sys/block").mkdirs()
        Files.createSymbolicLink(File(sys, "sys/block/$name").toPath(), real.toPath())
        File(sys, "dev/block").mkdirs()
        for (dev in listOf(name) + partitions) File(sys, "dev/block/$dev").createNewFile()
    }

    private fun run(context: String? = "u:object_r:app_data_file:s0:c123,c256,c512,c768"): String {
        val blkid = File(tmp.root, "blkid").apply {
            writeText("#!/bin/sh\ncase \"\$1\" in\n" + blkidAnswers.entries.joinToString("") { (d, a) -> "*/$d) echo '$a' ;;\n" } + "esac\n")
            setExecutable(true)
        }
        val mount = File(tmp.root, "mount").apply {
            writeText("#!/bin/sh\nfor a do printf '%s ' \"\$a\" >>${log.path}; done; echo >>${log.path}\n")
            setExecutable(true)
        }
        val script = File(tmp.root, "drives.sh").apply { writeText(RootDrivesCore.mountScript(10123, 10123, context)) }
        val pb = ProcessBuilder("sh", script.path).redirectErrorStream(true)
        pb.environment().putAll(mapOf("HD_SYS" to sys.path, "HD_BLKID" to blkid.path, "HD_MOUNT" to mount.path, "HD_MOUNTS" to mounts.path))
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    @Test fun mountsExt4PartitionsOfUsbDisksOnly() {
        disk("sda", usb = false, "sda1", "sda2")
        disk("sdg", usb = true, "sdg1", "sdg2")
        blkidAnswers["sda1"] = """/dev/block/sda1: UUID="aaaa-1111" TYPE="ext4""""
        blkidAnswers["sdg1"] = """/dev/block/sdg1: LABEL="Media" UUID="0f3c9e2a-77b1-4d2e-9a51-6a1f0e4b2c11" TYPE="ext4""""
        blkidAnswers["sdg2"] = """/dev/block/sdg2: UUID="1A2B-3C4D" TYPE="exfat""""
        val out = run()
        val drives = RootDrivesCore.parse(out)
        assertEquals(listOf(RootDrivesCore.Drive("${RootDrivesCore.BASE}/0f3c9e2a-77b1-4d2e-9a51-6a1f0e4b2c11", "Media")), drives)
        val calls = log.readLines()
        assertEquals(1, calls.size)
        assertTrue(calls[0], calls[0].startsWith("-t ext4 -o noatime,nosuid,nodev,context=\"u:object_r:app_data_file:s0:c123,c256,c512,c768\" "))
        assertTrue(calls[0], calls[0].contains("/dev/block/sdg1 "))
        assertTrue(File(sys, "mnt/homedroid-drives/0f3c9e2a-77b1-4d2e-9a51-6a1f0e4b2c11/Homedroid").isDirectory)
    }

    @Test fun wholeDiskFilesystemsWithoutPartitionsWork() {
        disk("sdh", usb = true)
        blkidAnswers["sdh"] = """/dev/block/sdh: UUID="deadbeef-0000-4000-8000-000000000001" TYPE="ext4""""
        assertEquals(1, RootDrivesCore.parse(run()).size)
    }

    @Test fun alreadyMountedDrivesAreReportedAndOthersLeftAlone() {
        disk("sdg", usb = true, "sdg1", "sdg2")
        blkidAnswers["sdg1"] = """/dev/block/sdg1: UUID="u-1" TYPE="ext4""""
        blkidAnswers["sdg2"] = """/dev/block/sdg2: UUID="u-2" TYPE="ext4""""
        mounts.appendText("/dev/block/sdg1 ${RootDrivesCore.BASE}/u-1 ext4 rw 0 0\n/dev/block/sdg2 /mnt/somewhere ext4 rw 0 0\n")
        val out = run()
        assertEquals(listOf("${RootDrivesCore.BASE}/u-1"), RootDrivesCore.parse(out).map { it.dir })
        assertTrue("nothing mounted", !log.exists())
    }

    @Test fun oddUuidsFallBackToThePartitionName() {
        disk("sdg", usb = true, "sdg1")
        blkidAnswers["sdg1"] = """/dev/block/sdg1: UUID="../../etc" TYPE="ext4""""
        assertEquals(listOf("${RootDrivesCore.BASE}/sdg1"), RootDrivesCore.parse(run()).map { it.dir })
    }

    @Test fun withoutAContextTheMountHasNoContextOption() {
        disk("sdg", usb = true, "sdg1")
        blkidAnswers["sdg1"] = """/dev/block/sdg1: UUID="u-1" TYPE="ext4""""
        run(context = null)
        assertTrue(log.readText().startsWith("-t ext4 -o noatime,nosuid,nodev /"))
    }

    @Test fun fileContextFollowsTheProcessContext() {
        assertEquals("u:object_r:app_data_file:s0:c123,c256,c512,c768", RootDrivesCore.fileContext("u:r:untrusted_app:s0:c123,c256,c512,c768\u0000"))
        assertEquals("u:object_r:app_data_file:s0", RootDrivesCore.fileContext("u:r:untrusted_app_27:s0"))
        assertNull(RootDrivesCore.fileContext("garbage"))
        assertNull(RootDrivesCore.fileContext("u:r:untrusted_app:s0:c1;reboot"))
    }

    @Test(expected = IllegalArgumentException::class) fun refusesInjectedContexts() {
        RootDrivesCore.mountScript(10123, 10123, "u:object_r:app_data_file:s0\"; reboot; \"")
    }

    @Test fun parseIgnoresFailuresAndStrangers() {
        assertEquals(emptyList<RootDrivesCore.Drive>(), RootDrivesCore.parse("failed|/dev/block/sdg1\nmounted|/etc|x\n"))
    }
}
