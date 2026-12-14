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
    private lateinit var noGpu: File
    private lateinit var vkFail: File
    private lateinit var cache: File
    private lateinit var shim: File

    @Before fun setUp() {
        dir = tmp.root
        log = File(dir, "calls.log")
        probeOut = File(dir, "probe.txt")
        failFlag = File(dir, "decode-fails")
        disable = File(dir, "no-hw-decode")
        noGpu = File(dir, "no-gpu-filters")
        vkFail = File(dir, "vulkan-fails")
        cache = File(dir, "cache")
        fake("jellyfin-ffmpeg", "printf 'JF' >>${log.path}; for a do printf '|%s' \"\$a\" >>${log.path}; done; echo >>${log.path}")
        fake("ffprobe", "cat ${probeOut.path} 2>/dev/null")
        fake(
            "android-ffmpeg",
            "printf 'AF' >>${log.path}; for a do printf '|%s' \"\$a\" >>${log.path}; done; echo >>${log.path}\n" +
                "case \" \$* \" in\n" +
                "*' -init_hw_device '*' -f null '*) [ -e ${vkFail.path} ] && exit 1 ;;\n" +
                "*' -f null '*) [ -e ${failFlag.path} ] && exit 1 ;;\nesac\nexit 0",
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
                    noGpuFile = noGpu.path,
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

    // Jellyfin's V4L2 chain: GetOverwriteColorPropertiesParam, GetSwScaleFilter (V4L2 rounding), format.
    private val scale = "trunc(min(max(iw\\,ih*a)\\,min(1280\\,720*a))/64)*64:trunc(min(max(iw/a\\,ih)\\,min(1280/a\\,720))/2)*2"
    private val jfVf = "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709,scale=$scale,format=yuv420p"
    private val gpuVf = "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709," +
        "format=yuv420p,hwupload,scale_vulkan=w=${scale.substringBefore(':')}:h=${scale.substringAfter(':')}:format=yuv420p,hwdownload,format=yuv420p," +
        "format=yuv420p"

    @Test fun jellyfinScaleMovesToTheGpuAfterAPassingTest() {
        probe("h264", "High")
        val (_, out) = run("-i", "in.mkv", "-vf", jfVf, "-c:v", "h264_v4l2m2m", "out.ts")
        val c = calls()
        assertEquals(3, c.size)
        assertTrue("vulkan test", c[1].contains("|-init_hw_device|vulkan=vk|-filter_hw_device|vk|-c:v|h264_mediacodec|-i|in.mkv|-frames:v|4|-vf|$gpuVf|-f|null|-"))
        assertEquals(
            "AF|-init_hw_device|vulkan=vk|-filter_hw_device|vk|-c:v|h264_mediacodec|-i|in.mkv|-vf|$gpuVf|-c:v|h264_mediacodec|out.ts",
            c[2],
        )
        assertTrue(out.contains("scaling on the GPU with Vulkan"))
        assertTrue(File(cache, "abc123/vulkan-scale-yuv420p.ok").exists())
    }

    @Test fun gpuScalingWorksWithHardwareDecodingOff() {
        probe("h264")
        disable.createNewFile()
        run("-i", "in.mkv", "-vf", jfVf, "-c:v", "h264_v4l2m2m", "out.ts")
        assertEquals("AF|-init_hw_device|vulkan=vk|-filter_hw_device|vk|-i|in.mkv|-vf|$gpuVf|-c:v|h264_mediacodec|out.ts", calls().last())
    }

    @Test fun failedVulkanTestKeepsCpuScalingAndIsRemembered() {
        probe("h264")
        vkFail.createNewFile()
        run("-i", "in.mkv", "-vf", jfVf, "-c:v", "h264_v4l2m2m", "out.ts")
        assertEquals("AF|-c:v|h264_mediacodec|-i|in.mkv|-vf|$jfVf|-c:v|h264_mediacodec|out.ts", calls().last())
        assertTrue(File(cache, "abc123/vulkan-scale-yuv420p.no").exists())
        log.delete()
        run("-i", "in.mkv", "-vf", jfVf, "-c:v", "h264_v4l2m2m", "out.ts")
        assertEquals("no second test", 1, calls().size)
    }

    @Test fun subtitleGraphsAndOddScalesStayOnTheCpu() {
        probe("h264")
        val complex = "[0:3]scale=1280:720[sub];[0:0]scale=1280:720[main];[main][sub]overlay"
        run("-i", "in.mkv", "-filter_complex", complex, "-c:v", "h264_v4l2m2m", "out.ts")
        assertTrue(calls().last().contains("|-filter_complex|$complex|"))
        for (vf in listOf("scale=640:360,scale=320:180", "scale=w=640:h=360", "scale=640:360:flags=lanczos", "yadif,format=yuv420p")) {
            log.delete()
            run("-i", "in.mkv", "-vf", vf, "-c:v", "h264_v4l2m2m", "out.ts")
            assertFalse(vf, calls().any { it.contains("init_hw_device") })
            assertTrue(vf, calls().last().contains("|-vf|$vf|"))
        }
    }

    @Test fun noGpuFileTurnsGpuScalingOff() {
        probe("h264")
        noGpu.createNewFile()
        run("-i", "in.mkv", "-vf", jfVf, "-c:v", "h264_v4l2m2m", "out.ts")
        assertFalse(calls().any { it.contains("init_hw_device") })
    }
}
