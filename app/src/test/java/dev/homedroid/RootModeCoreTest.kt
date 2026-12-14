package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootModeCoreTest {
    @Test fun plainWordsStayUnquoted() {
        assertEquals("/usr/bin/env", RootModeCore.shellQuote("/usr/bin/env"))
        assertEquals("PATH=/usr/bin:/bin", RootModeCore.shellQuote("PATH=/usr/bin:/bin"))
    }

    @Test fun awkwardWordsAreQuoted() {
        assertEquals("''", RootModeCore.shellQuote(""))
        assertEquals("'a b'", RootModeCore.shellQuote("a b"))
        assertEquals("'it'\\''s'", RootModeCore.shellQuote("it's"))
        assertEquals("'\$HOME'", RootModeCore.shellQuote("\$HOME"))
        assertEquals("'é'", RootModeCore.shellQuote("é"))
    }

    /** What the shell under su sees must be exactly the argv we built. */
    @Test fun shellLineRoundTripsThroughARealShell() {
        val argv = listOf("a b", "it's", "\$(touch /tmp/pwned)", "*", "x\ny", "\"q\"", "back\\slash", "", "--", "a\tb")
        val line = "set -- " + RootModeCore.shellLine(argv) + "; for a do printf '[%s]' \"\$a\"; done"
        val out = ProcessBuilder("sh", "-c", line).redirectErrorStream(true).start().let {
            val text = it.inputStream.bufferedReader().readText()
            it.waitFor()
            text
        }
        assertEquals(argv.joinToString("") { "[$it]" }, out)
    }

    @Test fun suCommandExecsTheQuotedLine() {
        assertEquals(listOf("su", "-c", "exec /a 'b c'"), RootModeCore.suCommand(listOf("/a", "b c")))
    }

    @Test fun recognisesRootId() {
        assertTrue(RootModeCore.isRootId("uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0"))
        assertFalse(RootModeCore.isRootId("uid=10123(u0_a123) gid=10123(u0_a123)"))
        assertFalse(RootModeCore.isRootId("Permission denied"))
    }

    @Test fun parsesStatusGroupsAndUid() {
        val status = "Name:\thomedroid\nUid:\t10123\t10123\t10123\t10123\nGid:\t10123\t10123\t10123\t10123\n" +
            "Groups:\t3003 9997 20123 50123 \n"
        assertEquals(listOf(3003, 9997, 20123, 50123), RootModeCore.parseGroups(status))
        assertEquals(10123, RootModeCore.parseUid(status))
        assertEquals(emptyList<Int>(), RootModeCore.parseGroups("Name:\tx\nGroups:\t\n"))
        assertNull(RootModeCore.parseUid("Name:\tx\n"))
    }

    @Test fun daemonGroupsAddMediaRwOnce() {
        assertEquals(listOf(3003, 9997, 1023), RootModeCore.daemonGroups(listOf(3003, 9997, 10123), 10123))
        assertEquals(listOf(1023), RootModeCore.daemonGroups(listOf(1023, 0), 10123))
    }

    @Test fun removableVolumesSkipFuse() {
        val raw = setOf("1A2B-3C4D")
        assertEquals("/mnt/media_rw/1A2B-3C4D/Movies", RootModeCore.rawPath("/storage/1A2B-3C4D/Movies", raw))
        assertEquals("/mnt/media_rw/1A2B-3C4D", RootModeCore.rawPath("/storage/1A2B-3C4D", raw))
    }

    @Test fun internalAndUnknownStorageStayOnFuse() {
        val raw = setOf("1A2B-3C4D")
        assertEquals("/storage/emulated/0/Movies", RootModeCore.rawPath("/storage/emulated/0/Movies", raw))
        assertEquals("/storage/9999-0000/x", RootModeCore.rawPath("/storage/9999-0000/x", raw))
        assertEquals("/data/user/0/dev.homedroid/files", RootModeCore.rawPath("/data/user/0/dev.homedroid/files", raw))
        assertEquals("/storage/self/primary", RootModeCore.rawPath("/storage/self/primary", setOf("self")))
    }

    @Test fun parsesVolumeListing() {
        assertEquals(setOf("1A2B-3C4D", "usb_1"), RootModeCore.parseVolumes("1A2B-3C4D\n\nusb_1\n../x\n"))
    }

    @Test fun buildsLauncherArguments() {
        val args = RootModeCore.launcherArgs(
            exe = "/lib/libhdroot.so", rootfs = "/files/alpine", workdir = "/root",
            uid = 10123, gid = 10123, groups = listOf(3003, 1023), pidFile = "/files/run/root/jellyfin.pid",
            binds = listOf("/dev" to "/dev", "/files/home" to "/mnt/homedroid"),
            argv = listOf("/usr/bin/env", "-i", "HOME=/root", "jellyfin"),
        )
        assertEquals(
            listOf(
                "/lib/libhdroot.so", "--root", "/files/alpine", "--workdir", "/root", "--uid", "10123", "--gid", "10123",
                "--groups", "3003,1023", "--pidfile", "/files/run/root/jellyfin.pid", "--oom", "-500",
                "--bind", "/dev", "--bind", "/files/home:/mnt/homedroid",
                "--", "/usr/bin/env", "-i", "HOME=/root", "jellyfin",
            ),
            args,
        )
    }

    @Test(expected = IllegalArgumentException::class) fun refusesColonsInBindPaths() {
        RootModeCore.launcherArgs("/x", "/r", "/", 1, 1, emptyList(), "/p", listOf("/a:b" to "/c"), listOf("/bin/true"))
    }

    @Test fun rootOnlyWhenEverythingLinesUp() {
        assertTrue(RootModeCore.usesRoot(enabled = true, granted = true, launcherPresent = true, sysvipc = false))
        assertFalse(RootModeCore.usesRoot(enabled = false, granted = true, launcherPresent = true, sysvipc = false))
        assertFalse(RootModeCore.usesRoot(enabled = true, granted = false, launcherPresent = true, sysvipc = false))
        assertFalse(RootModeCore.usesRoot(enabled = true, granted = true, launcherPresent = false, sysvipc = false))
        assertFalse(RootModeCore.usesRoot(enabled = true, granted = true, launcherPresent = true, sysvipc = true))
    }

    @Test fun parsesPidFiles() {
        assertEquals(4321, RootModeCore.parsePid("4321\n"))
        assertNull(RootModeCore.parsePid("1"))
        assertNull(RootModeCore.parsePid("abc"))
        assertNull(RootModeCore.parsePid(""))
    }

    @Test fun parsesProcessStartTime() {
        val stat = "4321 (my (odd) name) S 1 4321 4321 0 -1 4194560 100 0 0 0 5 3 0 0 20 0 4 0 987654 1000 50"
        assertEquals(987654L, RootModeCore.parseStartTicks(stat))
        assertNull(RootModeCore.parseStartTicks("garbage"))
    }

    @Test fun reusedPidsAreNotTrusted() {
        assertTrue(RootModeCore.pidStillOwnsFile(processStartMs = 10_000, fileWrittenMs = 10_050))
        assertTrue(RootModeCore.pidStillOwnsFile(processStartMs = 11_000, fileWrittenMs = 10_050))
        assertFalse(RootModeCore.pidStillOwnsFile(processStartMs = 60_000, fileWrittenMs = 10_050))
    }

    @Test fun passesCapabilitiesThrough() {
        val args = RootModeCore.launcherArgs("/x", "/", "/", 1, 1, emptyList(), "/p", emptyList(), listOf("/system/bin/sh"), caps = listOf("dac_override"))
        assertEquals(listOf("--caps", "dac_override"), args.subList(args.indexOf("--caps"), args.indexOf("--caps") + 2))
        assertFalse("no flag without caps", RootModeCore.launcherArgs("/x", "/", "/", 1, 1, emptyList(), "/p", emptyList(), listOf("/bin/true")).contains("--caps"))
    }

    @Test(expected = IllegalArgumentException::class) fun refusesUnknownCapabilities() {
        RootModeCore.launcherArgs("/x", "/", "/", 1, 1, emptyList(), "/p", emptyList(), listOf("/bin/true"), caps = listOf("sys_admin"))
    }
}
