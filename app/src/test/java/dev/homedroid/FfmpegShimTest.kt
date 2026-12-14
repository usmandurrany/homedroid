package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Runs the generated shim with a real shell against fake ffmpeg/ffprobe programs. */
class FfmpegShimTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var log: File
    private lateinit var probeOut: File
    private lateinit var failFlag: File
    private lateinit var disable: File
    private lateinit var cache: File
    private lateinit var shim: File

    @Before fun setUp() {
        dir = tmp.root
        log = File(dir, "calls.log")
        probeOut = File(dir, "probe.txt")
        failFlag = File(dir, "decode-fails")
        disable = File(dir, "no-hw-decode")
        cache = File(dir, "cache")
        fake("jellyfin-ffmpeg", "printf 'JF' >>${log.path}; for a do printf '|%s' \"\$a\" >>${log.path}; done; echo >>${log.path}")
        fake("ffprobe", "cat ${probeOut.path} 2>/dev/null")
        fake(
            "android-ffmpeg",
            "printf 'AF' >>${log.path}; for a do printf '|%s' \"\$a\" >>${log.path}; done; echo >>${log.path}\n" +
                "case \" \$* \" in *' -f null '*) [ -e ${failFlag.path} ] && exit 1 ;; esac\nexit 0",
        )
        shim = File(dir, "ffmpeg").apply {
            writeText(
                FfmpegShim.script(
                    jellyfinFfmpeg = File(dir, "jellyfin-ffmpeg").path,
                    ffprobe = File(dir, "ffprobe").path,
                    androidFfmpeg = File(dir, "android-ffmpeg").path,
                    cacheDir = cache.path,
                    stamp = "abc123",
                    disableFile = disable.path,
                )
            )
            setExecutable(true)
        }
    }

    private fun fake(name: String, body: String) =
        File(dir, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    private fun probe(codec: String, profile: String = "Main", pix: String = "yuv420p") =
        probeOut.writeText("codec_name=$codec\nprofile=$profile\npix_fmt=$pix\n")

    private fun run(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf("sh", shim.path) + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    private fun calls() = if (log.exists()) log.readLines() else emptyList()

    private val hw = arrayOf("-y", "-i", "file:/media/My Movie.mkv", "-c:v", "h264_v4l2m2m", "-c:a", "libfdk_aac", "/tmp/out.ts")

    @Test fun commandsWithoutV4l2GoToJellyfinFfmpegUntouched() {
        probe("h264")
        run("-i", "a b.mkv", "-c:v", "libx264", "out.mp4")
        assertEquals(listOf("JF|-i|a b.mkv|-c:v|libx264|out.mp4"), calls())
    }

    @Test fun decodesInHardwareAfterAPassingTest() {
        probe("hevc", "Main 10", "yuv420p10le")
        val (rc, out) = run(*hw)
        assertEquals(0, rc)
        val c = calls()
        assertEquals(2, c.size)
        assertTrue("one-time test decode", c[0].startsWith("AF|-nostdin|-v|error|-c:v|hevc_mediacodec|-i|file:/media/My Movie.mkv|-frames:v|8|-f|null|-"))
        assertEquals("AF|-y|-c:v|hevc_mediacodec|-i|file:/media/My Movie.mkv|-c:v|h264_mediacodec|-c:a|aac|/tmp/out.ts", c[1])
        assertTrue(out.contains("decoding on the video engine with hevc_mediacodec"))
        assertTrue(File(cache, "abc123/hevc_mediacodec-Main_10-yuv420p10le.ok").exists())
    }

    @Test fun cachedResultSkipsTheTest() {
        probe("h264", "High")
        run(*hw)
        log.delete()
        run(*hw)
        assertEquals(listOf("AF|-y|-c:v|h264_mediacodec|-i|file:/media/My Movie.mkv|-c:v|h264_mediacodec|-c:a|aac|/tmp/out.ts"), calls())
    }

    @Test fun failedTestFallsBackToSoftwareAndIsRemembered() {
        probe("av1")
        failFlag.createNewFile()
        run(*hw)
        assertEquals("AF|-y|-i|file:/media/My Movie.mkv|-c:v|h264_mediacodec|-c:a|aac|/tmp/out.ts", calls().last())
        assertTrue(File(cache, "abc123/av1_mediacodec-Main-yuv420p.no").exists())
        log.delete()
        failFlag.delete()
        run(*hw)
        assertEquals("no second test", 1, calls().size)
        assertFalse(calls().single().contains("av1_mediacodec"))
    }

    @Test fun unknownCodecsStayInSoftware() {
        probe("prores")
        run(*hw)
        assertEquals(listOf("AF|-y|-i|file:/media/My Movie.mkv|-c:v|h264_mediacodec|-c:a|aac|/tmp/out.ts"), calls())
    }

    @Test fun aDecoderJellyfinChoseIsKept() {
        probe("h264")
        run("-c:v", "h264", "-i", "in.mkv", "-c:v", "h264_v4l2m2m", "out.ts")
        assertEquals(listOf("AF|-c:v|h264|-i|in.mkv|-c:v|h264_mediacodec|out.ts"), calls())
    }

    @Test fun disableFileTurnsHardwareDecodingOff() {
        probe("h264")
        disable.createNewFile()
        run(*hw)
        assertEquals(listOf("AF|-y|-i|file:/media/My Movie.mkv|-c:v|h264_mediacodec|-c:a|aac|/tmp/out.ts"), calls())
    }

    @Test fun onlyTheFirstInputGetsTheDecoder() {
        probe("h264")
        run("-i", "video.mkv", "-i", "subs.srt", "-c:v", "h264_v4l2m2m", "out.ts")
        assertEquals("AF|-c:v|h264_mediacodec|-i|video.mkv|-i|subs.srt|-c:v|h264_mediacodec|out.ts", calls().last())
    }

    @Test fun everyProbedCodecMapsToADecoder() {
        assertEquals("h264_mediacodec", FfmpegShim.DECODERS["h264"])
        assertEquals("mpeg2_mediacodec", FfmpegShim.DECODERS["mpeg2video"])
        assertTrue(FfmpegShim.DECODERS.values.all { it.endsWith("_mediacodec") })
    }
}
