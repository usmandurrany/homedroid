package dev.homedroid

/**
 * Charge limiting and heat control on a rooted phone ([RootMode]). Both are a small shell loop
 * that Homedroid runs as a supervised daemon through hdroot, as the app's own user keeping only
 * CAP_DAC_OVERRIDE, which lets it write the kernel's battery and CPU frequency files.
 *
 * Charge limiting: if the kernel has native thresholds (Pixel's charge_stop_level and
 * charge_start_level, or the standard charge_control_end_threshold/start_threshold), they are set
 * once and the kernel does the rest. Otherwise the loop stops charging at [Settings.stop]% and
 * resumes at [Settings.resume]% by toggling the first of [TOGGLES] that actually stops charging
 * on this phone (tried while plugged in; one that leaves the battery "Charging" is undone).
 *
 * Heat control: when the battery reaches [Settings.hot] °C, each CPU cluster's top speed is
 * capped to the fastest available frequency at or below [Settings.capPercent]% of its maximum,
 * and released again at [Settings.cool] °C.
 *
 * On exit (Homedroid stopping it, the feature switched off, root mode off) charging is resumed,
 * native thresholds go back to 100/0 and every CPU cluster back to its hardware maximum. A copy
 * killed without that cleanup is picked up by the next one: it notices charging left off.
 *
 * Pure text so it is tested with a real shell against fake sysfs trees (RootPowerCoreTest).
 * HD_SYS (a path prefix), HD_TICK, HD_SETTLE and HD_MAX_TICKS exist for those tests.
 */
object RootPowerCore {
    data class Settings(
        val charge: Boolean,
        val stop: Int = 80,
        val resume: Int = 75,
        val heat: Boolean,
        val hot: Int = 42,
        val cool: Int = 39,
        val capPercent: Int = 70,
    ) {
        init {
            require(stop in 50..100 && resume in 40 until stop) { "charge band $resume..$stop" }
            require(hot in 35..60 && cool in 30 until hot) { "heat band $cool..$hot" }
            require(capPercent in 30..95) { "cap $capPercent%" }
        }
    }

    /** Kernel thresholds: stop file and start file, relative to the sysfs prefix. */
    val NATIVE = listOf(
        "/sys/devices/platform/google,charger/charge_stop_level" to "/sys/devices/platform/google,charger/charge_start_level",
        "/sys/class/power_supply/battery/charge_control_end_threshold" to "/sys/class/power_supply/battery/charge_control_start_threshold",
    )

    /** Charging switches seen across vendors: file, value that allows charging, value that stops it. */
    val TOGGLES = listOf(
        Triple("/sys/class/power_supply/battery/input_suspend", "0", "1"),
        Triple("/sys/class/qcom-battery/input_suspend", "0", "1"),
        Triple("/sys/class/power_supply/battery/charging_enabled", "1", "0"),
        Triple("/sys/class/power_supply/battery/battery_charging_enabled", "1", "0"),
        Triple("/sys/class/power_supply/battery/charge_disable", "0", "1"),
        Triple("/sys/class/power_supply/battery/op_disable_charge", "0", "1"),
        Triple("/sys/class/power_supply/battery/mmi_charging_enable", "1", "0"),
        Triple("/sys/class/power_supply/battery/store_mode", "0", "1"),
        Triple("/sys/class/power_supply/battery/batt_slate_mode", "0", "1"),
        Triple("/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"),
    )

    fun script(s: Settings): String {
        val native = NATIVE.joinToString("\n") { (stop, start) -> "$stop|$start" }
        val toggles = TOGGLES.joinToString("\n") { (f, on, off) -> "$f|$on|$off" }
        return """
            |#!/system/bin/sh
            |# Written by Homedroid on every start; edits are overwritten. See RootPowerCore.kt.
            |sys=${'$'}{HD_SYS:-}
            |tick=${'$'}{HD_TICK:-30}
            |settle=${'$'}{HD_SETTLE:-5}
            |max_ticks=${'$'}{HD_MAX_TICKS:-0}
            |charge=${if (s.charge) 1 else 0} stop=${s.stop} resume=${s.resume}
            |heat=${if (s.heat) 1 else 0} hot=${s.hot} cool=${s.cool} cap_pct=${s.capPercent}
            |bat=${'$'}sys/sys/class/power_supply/battery
            |nl='
            |'
            |
            |say() { echo "power: ${'$'}*"; }
            |rd() { cat "${'$'}1" 2>/dev/null; }
            |put() { printf '%s\n' "${'$'}2" >"${'$'}1" 2>/dev/null; }
            |num() { case ${'$'}1 in ''|*[!0-9-]*) return 1 ;; esac; }
            |
            |native_stop= native_start= toggle= on= off= charging=on capped=
            |
            |restore() {
            |	if [ -n "${'$'}native_stop" ]; then
            |		put "${'$'}native_stop" 100
            |		[ -n "${'$'}native_start" ] && put "${'$'}native_start" 0
            |	fi
            |	[ "${'$'}charging" = off ] && put "${'$'}toggle" "${'$'}on"
            |	[ -n "${'$'}capped" ] && uncap
            |	say "stopped; charging and CPU speeds restored"
            |}
            |
            |cap() {
            |	for p in ${'$'}sys/sys/devices/system/cpu/cpufreq/policy*; do
            |		[ -d "${'$'}p" ] || continue
            |		top=$(rd "${'$'}p/cpuinfo_max_freq"); num "${'$'}top" || continue
            |		want=$((top * cap_pct / 100)) pick=
            |		for f in $(rd "${'$'}p/scaling_available_frequencies"); do
            |			num "${'$'}f" || continue
            |			if [ "${'$'}f" -le "${'$'}want" ] && { [ -z "${'$'}pick" ] || [ "${'$'}f" -gt "${'$'}pick" ]; }; then pick=${'$'}f; fi
            |		done
            |		put "${'$'}p/scaling_max_freq" "${'$'}{pick:-${'$'}want}"
            |	done
            |	capped=1
            |}
            |
            |uncap() {
            |	for p in ${'$'}sys/sys/devices/system/cpu/cpufreq/policy*; do
            |		top=$(rd "${'$'}p/cpuinfo_max_freq"); num "${'$'}top" && put "${'$'}p/scaling_max_freq" "${'$'}top"
            |	done
            |	capped=
            |}
            |
            |plugged() { case $(rd "${'$'}bat/status") in Charging|Full) return 0 ;; esac; return 1; }
            |
            |# Tries each switch in turn; keeps the first that takes the battery out of "Charging".
            |stop_charging() {
            |	if [ -n "${'$'}toggle" ]; then put "${'$'}toggle" "${'$'}off"; charging=off; return 0; fi
            |	old_ifs=${'$'}IFS; IFS=${'$'}nl
            |	for line in ${'$'}toggles; do
            |		IFS=${'$'}old_ifs
            |		f=${'$'}sys${'$'}{line%%\|*}; rest=${'$'}{line#*\|}; v_on=${'$'}{rest%%\|*}; v_off=${'$'}{rest#*\|}
            |		[ -w "${'$'}f" ] || continue
            |		put "${'$'}f" "${'$'}v_off" || continue
            |		sleep "${'$'}settle"
            |		if [ "$(rd "${'$'}bat/status")" != Charging ]; then
            |			toggle=${'$'}f on=${'$'}v_on off=${'$'}v_off charging=off
            |			say "charging stopped through ${'$'}f"
            |			return 0
            |		fi
            |		put "${'$'}f" "${'$'}v_on"
            |	done
            |	IFS=${'$'}old_ifs
            |	say "no charging switch worked on this phone; charge limiting is off"
            |	charge=0
            |	return 1
            |}
            |
            |toggles='$toggles'
            |natives='$native'
            |
            |trap 'restore; exit 0' TERM INT HUP
            |
            |if [ "${'$'}charge" = 1 ]; then
            |	old_ifs=${'$'}IFS; IFS=${'$'}nl
            |	for line in ${'$'}natives; do
            |		s_f=${'$'}sys${'$'}{line%%\|*}; r_f=${'$'}sys${'$'}{line#*\|}
            |		if [ -w "${'$'}s_f" ]; then
            |			native_stop=${'$'}s_f
            |			[ -w "${'$'}r_f" ] && native_start=${'$'}r_f
            |			break
            |		fi
            |	done
            |	IFS=${'$'}old_ifs
            |	if [ -n "${'$'}native_stop" ]; then
            |		[ -n "${'$'}native_start" ] && put "${'$'}native_start" "${'$'}resume"
            |		put "${'$'}native_stop" "${'$'}stop"
            |		say "the kernel keeps the battery between ${'$'}resume% and ${'$'}stop% (${'$'}native_stop)"
            |	else
            |		# A copy that was killed may have left charging off: pick that switch up.
            |		old_ifs=${'$'}IFS; IFS=${'$'}nl
            |		for line in ${'$'}toggles; do
            |			f=${'$'}sys${'$'}{line%%\|*}; rest=${'$'}{line#*\|}; v_on=${'$'}{rest%%\|*}; v_off=${'$'}{rest#*\|}
            |			if [ -w "${'$'}f" ] && [ "$(rd "${'$'}f")" = "${'$'}v_off" ]; then
            |				toggle=${'$'}f on=${'$'}v_on off=${'$'}v_off charging=off
            |				break
            |			fi
            |		done
            |		IFS=${'$'}old_ifs
            |	fi
            |fi
            |# Likewise CPU clusters a killed copy left capped.
            |if [ "${'$'}heat" = 1 ]; then
            |	for p in ${'$'}sys/sys/devices/system/cpu/cpufreq/policy*; do
            |		top=$(rd "${'$'}p/cpuinfo_max_freq"); now=$(rd "${'$'}p/scaling_max_freq")
            |		if num "${'$'}top" && num "${'$'}now" && [ "${'$'}now" -lt "${'$'}top" ]; then capped=1; fi
            |	done
            |fi
            |say "started (charge limit: ${'$'}charge, heat control: ${'$'}heat)"
            |
            |n=0
            |while :; do
            |	if [ "${'$'}charge" = 1 ] && [ -z "${'$'}native_stop" ]; then
            |		level=$(rd "${'$'}bat/capacity")
            |		if num "${'$'}level"; then
            |			if [ "${'$'}charging" = on ] && [ "${'$'}level" -ge "${'$'}stop" ] && plugged; then
            |				stop_charging
            |			elif [ "${'$'}charging" = off ] && [ "${'$'}level" -le "${'$'}resume" ]; then
            |				put "${'$'}toggle" "${'$'}on"; charging=on
            |				say "charging resumed at ${'$'}level%"
            |			fi
            |		fi
            |	fi
            |	if [ "${'$'}heat" = 1 ]; then
            |		t=$(rd "${'$'}bat/temp")
            |		if num "${'$'}t"; then
            |			if [ -z "${'$'}capped" ] && [ "${'$'}t" -ge $((hot * 10)) ]; then
            |				cap; say "battery at $((t / 10))°C: CPU capped to ${'$'}cap_pct%"
            |			elif [ -n "${'$'}capped" ] && [ "${'$'}t" -le $((cool * 10)) ]; then
            |				uncap; say "battery at $((t / 10))°C: CPU back to full speed"
            |			fi
            |		fi
            |	fi
            |	n=$((n + 1))
            |	if [ "${'$'}max_ticks" -gt 0 ] && [ "${'$'}n" -ge "${'$'}max_ticks" ]; then
            |		[ -z "${'$'}HD_KEEP" ] && restore
            |		exit 0
            |	fi
            |	sleep "${'$'}tick" &
            |	wait ${'$'}!
            |done
            |""".trimMargin()
    }
}
