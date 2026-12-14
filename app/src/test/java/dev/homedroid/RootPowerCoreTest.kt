package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs the generated power script with a real shell against fake sysfs trees. */
class RootPowerCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var sys: File
    private lateinit var bat: File
    private lateinit var script: File

    @Before fun setUp() {
        sys = tmp.newFolder("sysroot")
        bat = File(sys, "sys/class/power_supply/battery").apply { mkdirs() }
    }

    private fun file(path: String, value: String) = File(sys, path.removePrefix("/")).apply {
        parentFile!!.mkdirs()
        writeText("$value\n")
    }

    private fun value(path: String) = File(sys, path.removePrefix("/")).readText().trim()

    private fun battery(level: Int, status: String, tempTenths: Int = 300) {
        file("/sys/class/power_supply/battery/capacity", "$level")
        file("/sys/class/power_supply/battery/status", status)
        file("/sys/class/power_supply/battery/temp", "$tempTenths")
    }

    private fun write(s: RootPowerCore.Settings) {
        script = File(tmp.root, "power.sh").apply { writeText(RootPowerCore.script(s)) }
    }

    private fun run(ticks: Int = 1, keep: Boolean = false): String {
        val pb = ProcessBuilder("sh", script.path).redirectErrorStream(true)
        pb.environment().putAll(mapOf("HD_SYS" to sys.path, "HD_TICK" to "0", "HD_SETTLE" to "0", "HD_MAX_TICKS" to "$ticks"))
        if (keep) pb.environment()["HD_KEEP"] = "1"
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("script finished", p.waitFor(20, TimeUnit.SECONDS))
        return out
    }

    @Test fun stopsChargingAtTheLimitThroughTheFirstWorkingSwitch() {
        write(RootPowerCore.Settings(charge = true, heat = false))
        battery(82, "Full")
        file("/sys/class/power_supply/battery/input_suspend", "0")
        val out = run(keep = true)
        assertEquals("1", value("/sys/class/power_supply/battery/input_suspend"))
        assertTrue(out, out.contains("charging stopped through"))
    }

    @Test fun aSwitchThatLeavesTheBatteryChargingIsUndoneAndTheNextIsTried() {
        write(RootPowerCore.Settings(charge = true, heat = false))
        battery(90, "Charging") // the fake battery never reacts
        file("/sys/class/power_supply/battery/input_suspend", "0")
        file("/sys/class/power_supply/battery/charging_enabled", "1")
        val out = run(keep = true)
        assertEquals("0", value("/sys/class/power_supply/battery/input_suspend"))
        assertEquals("1", value("/sys/class/power_supply/battery/charging_enabled"))
        assertTrue(out, out.contains("no charging switch worked"))
    }

    @Test fun belowTheLimitOrUnpluggedNothingIsTouched() {
        write(RootPowerCore.Settings(charge = true, heat = false))
        file("/sys/class/power_supply/battery/input_suspend", "0")
        battery(60, "Charging")
        run(keep = true)
        assertEquals("0", value("/sys/class/power_supply/battery/input_suspend"))
        battery(95, "Discharging")
        run(keep = true)
        assertEquals("0", value("/sys/class/power_supply/battery/input_suspend"))
    }

    @Test fun resumesChargingLeftOffByAKilledCopy() {
        write(RootPowerCore.Settings(charge = true, heat = false))
        battery(70, "Discharging")
        file("/sys/class/power_supply/battery/charging_enabled", "0")
        val out = run(keep = true)
        assertEquals("1", value("/sys/class/power_supply/battery/charging_enabled"))
        assertTrue(out, out.contains("charging resumed at 70%"))
    }

    @Test fun nativeThresholdsAreSetThenRestored() {
        write(RootPowerCore.Settings(charge = true, stop = 85, resume = 80, heat = false))
        battery(50, "Charging")
        val stop = "/sys/devices/platform/google,charger/charge_stop_level"
        val start = "/sys/devices/platform/google,charger/charge_start_level"
        file(stop, "100"); file(start, "0")
        file("/sys/class/power_supply/battery/input_suspend", "0")
        run(keep = true)
        assertEquals("85", value(stop))
        assertEquals("80", value(start))
        run()
        assertEquals("100", value(stop))
        assertEquals("0", value(start))
        assertEquals("the toggle is left alone", "0", value("/sys/class/power_supply/battery/input_suspend"))
    }

    private fun policy(n: Int, max: Int, freqs: String) {
        val p = "/sys/devices/system/cpu/cpufreq/policy$n"
        file("$p/cpuinfo_max_freq", "$max")
        file("$p/scaling_max_freq", "$max")
        file("$p/scaling_available_frequencies", freqs)
    }

    @Test fun capsEachClusterWhenHotAndRestoresOnExit() {
        write(RootPowerCore.Settings(charge = false, heat = true))
        battery(50, "Discharging", tempTenths = 455)
        policy(0, 1800000, "300000 1000000 1200000 1500000 1800000")
        policy(4, 2400000, "500000 1600000 1700000 2000000 2400000")
        val out = run(keep = true)
        assertEquals("1200000", value("/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq")) // <= 1260000
        assertEquals("1600000", value("/sys/devices/system/cpu/cpufreq/policy4/scaling_max_freq")) // <= 1680000
        assertTrue(out, out.contains("battery at 45°C: CPU capped to 70%"))
        // The next copy finds the battery cool, and either way restores the hardware maximum on exit.
        battery(50, "Discharging", tempTenths = 300)
        run()
        assertEquals("1800000", value("/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq"))
        assertEquals("2400000", value("/sys/devices/system/cpu/cpufreq/policy4/scaling_max_freq"))
    }

    @Test fun coolBatteryLeavesSpeedsAlone() {
        write(RootPowerCore.Settings(charge = false, heat = true))
        battery(50, "Discharging", tempTenths = 400)
        policy(0, 1800000, "300000 1800000")
        run(keep = true)
        assertEquals("1800000", value("/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq"))
    }

    @Test fun termRestoresChargingRightAway() {
        write(RootPowerCore.Settings(charge = true, heat = false))
        battery(90, "Full")
        file("/sys/class/power_supply/battery/input_suspend", "0")
        val pb = ProcessBuilder("sh", script.path).redirectErrorStream(true)
        pb.environment().putAll(mapOf("HD_SYS" to sys.path, "HD_TICK" to "60", "HD_SETTLE" to "0"))
        val p = pb.start()
        // A script that never stops charging would leave readLine waiting: kill it after a while.
        Thread { if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroyForcibly() }.apply { isDaemon = true; start() }
        val reader = p.inputStream.bufferedReader()
        while (true) { val line = reader.readLine() ?: break; if ("charging stopped" in line) break }
        assertEquals("1", value("/sys/class/power_supply/battery/input_suspend"))
        p.destroy() // SIGTERM
        assertTrue("exits promptly", p.waitFor(10, TimeUnit.SECONDS))
        assertEquals("0", value("/sys/class/power_supply/battery/input_suspend"))
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsAnInvertedBand() {
        RootPowerCore.Settings(charge = true, stop = 70, resume = 80, heat = false)
    }
}
