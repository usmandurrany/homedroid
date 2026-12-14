package dev.homedroid

/**
 * The ffmpeg shim Jellyfin runs ([Alpine] writes it on every start). Jellyfin can't drive
 * MediaCodec, but it can drive V4L2 encoders, so commands naming a *_v4l2m2m encoder run
 * Android's FFmpeg with the matching *_mediacodec encoder; everything else runs Alpine's
 * jellyfin-ffmpeg.
 *
 * Hardware decoding: on those commands the shim also decodes on the phone's video engine. It
 * probes the first input's video codec, profile and pixel format, and adds the matching
 * *_mediacodec decoder before `-i`. Phones differ in what their decoders take (HEVC 10-bit, AV1),
 * so the first time each combination comes up a short test decode decides, and the answer is
 * cached per Android FFmpeg build and OS build ([stamp]). A failed test, an unknown codec, a
 * decoder Jellyfin already chose, or the [disableFile] existing all leave decoding in software,
 * exactly as before.
 *
 * GPU scaling: when Jellyfin's filters are a plain `-vf` chain with one software `scale=W:H`
 * (its V4L2 path without burned-in subtitles), that step moves to the GPU through Vulkan:
 * `format=yuv420p,hwupload,scale_vulkan=w=W:h=H:format=yuv420p,hwdownload,format=yuv420p`, with
 * the same size expressions. Like decoding, a one-time test run decides whether this phone's
 * Vulkan driver takes it; graphs with subtitles (`-filter_complex`), several scales or named
 * scale options, a failed test, or [noGpuFile] keep CPU scaling.
 *
 * Pure text so it is tested with a real shell on the JVM (FfmpegShimTest).
 */
object FfmpegShim {
    /** Video codec name from ffprobe to Android FFmpeg's MediaCodec decoder. */
    val DECODERS = mapOf(
        "h264" to "h264_mediacodec",
        "hevc" to "hevc_mediacodec",
        "vp8" to "vp8_mediacodec",
        "vp9" to "vp9_mediacodec",
        "av1" to "av1_mediacodec",
        "mpeg2video" to "mpeg2_mediacodec",
        "mpeg4" to "mpeg4_mediacodec",
    )

    /** Seconds the one-time test decode may take before it counts as a failure. */
    const val TEST_TIMEOUT_S = 20

    fun script(
        jellyfinFfmpeg: String,
        ffprobe: String,
        androidFfmpeg: String,
        cacheDir: String,
        stamp: String,
        disableFile: String,
        noGpuFile: String,
    ): String {
        val cases = DECODERS.entries.joinToString("\n") { (codec, dec) -> "\t\t$codec) decoder=$dec ;;" }
        return """
            |#!/bin/sh
            |# Written by Homedroid on every start; edits are overwritten. See FfmpegShim.kt.
            |case " $* " in
            |*_v4l2m2m*) ;;
            |*) exec $jellyfinFfmpeg "$@" ;;
            |esac
            |
            |android="env -i ANDROID_ROOT=/system ANDROID_DATA=/data ANDROID_ART_ROOT=/apex/com.android.art ANDROID_I18N_ROOT=/apex/com.android.i18n ANDROID_TZDATA_ROOT=/apex/com.android.tzdata PATH=/system/bin $androidFfmpeg"
            |
            |# The first input, and its video codec, profile and pixel format.
            |input= prev= chosen=
            |for arg do
            |	if [ "${'$'}prev" = -i ]; then input=${'$'}arg; break; fi
            |	case ${'$'}arg in
            |	-c:v|-c:v:0|-codec:v|-codec:v:0|-vcodec|-hwaccel) chosen=1 ;;
            |	esac
            |	prev=${'$'}arg
            |done
            |codec= profile= pixfmt=
            |if [ -n "${'$'}input" ]; then
            |	probe=$($ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,profile,pix_fmt -of default=noprint_wrappers=1 "${'$'}input" 2>/dev/null)
            |	nl='
            |'
            |	old_ifs=${'$'}IFS; IFS=${'$'}nl
            |	for line in ${'$'}probe; do
            |		case ${'$'}line in
            |		codec_name=*) codec=${'$'}{line#codec_name=} ;;
            |		profile=*) profile=${'$'}{line#profile=} ;;
            |		pix_fmt=*) pixfmt=${'$'}{line#pix_fmt=} ;;
            |		esac
            |	done
            |	IFS=${'$'}old_ifs
            |fi
            |
            |# Hardware decoding: the MediaCodec decoder for that video, unless the command already
            |# picks a decoder or $disableFile exists.
            |decoder=
            |if [ ! -e $disableFile ] && [ -n "${'$'}input" ] && [ -z "${'$'}chosen" ]; then
            |	case ${'$'}codec in
            |$cases
            |	esac
            |	if [ -n "${'$'}decoder" ]; then
            |		cache=$cacheDir/$stamp
            |		key=$(printf '%s-%s-%s' "${'$'}decoder" "${'$'}profile" "${'$'}pixfmt" | tr -c 'A-Za-z0-9_.-' '_')
            |		if [ -f "${'$'}cache/${'$'}key.ok" ]; then
            |			:
            |		elif [ -f "${'$'}cache/${'$'}key.no" ]; then
            |			decoder=
            |		else
            |			mkdir -p "${'$'}cache"
            |			limit=
            |			command -v timeout >/dev/null 2>&1 && limit="timeout $TEST_TIMEOUT_S"
            |			if ${'$'}limit ${'$'}android -nostdin -v error -c:v "${'$'}decoder" -i "${'$'}input" -frames:v 8 -f null - </dev/null >/dev/null 2>&1; then
            |				: >"${'$'}cache/${'$'}key.ok"
            |			else
            |				: >"${'$'}cache/${'$'}key.no"
            |				decoder=
            |			fi
            |		fi
            |	fi
            |fi
            |
            |# GPU scaling: rewrite a plain -vf chain's single positional scale= into Vulkan filters.
            |vkprog='{
            |	s = $0; n = 0; cur = ""; i = 1; len = length(s)
            |	while (i <= len) {
            |		c = substr(s, i, 1)
            |		if (c == "\\") { cur = cur c substr(s, i + 1, 1); i += 2; continue }
            |		if (c == ",") { el[++n] = cur; cur = ""; i++; continue }
            |		cur = cur c; i++
            |	}
            |	el[++n] = cur
            |	hits = 0
            |	for (k = 1; k <= n; k++) if (el[k] ~ /^scale=/) { hits++; at = k }
            |	if (hits != 1 || s ~ /[][;]/) { print s; exit }
            |	args = substr(el[at], 7); colons = 0; i = 1; len = length(args)
            |	while (i <= len) {
            |		c = substr(args, i, 1)
            |		if (c == "\\") { i += 2; continue }
            |		if (c == ":") { colons++; cut = i }
            |		i++
            |	}
            |	w = substr(args, 1, cut - 1); h = substr(args, cut + 1)
            |	if (colons != 1 || w == "" || h == "" || w ~ /=/ || h ~ /=/) { print s; exit }
            |	el[at] = "format=yuv420p,hwupload,scale_vulkan=w=" w ":h=" h ":format=yuv420p,hwdownload,format=yuv420p"
            |	out = el[1]
            |	for (k = 2; k <= n; k++) out = out "," el[k]
            |	print out
            |}'
            |gpu= vf= newvf=
            |if [ ! -e $noGpuFile ] && [ -n "${'$'}input" ]; then
            |	prev= complex=
            |	for arg do
            |		case ${'$'}prev in -vf|-filter:v) vf=${'$'}arg ;; esac
            |		case ${'$'}arg in -filter_complex|-lavfi) complex=1 ;; esac
            |		prev=${'$'}arg
            |	done
            |	if [ -n "${'$'}vf" ] && [ -z "${'$'}complex" ]; then
            |		newvf=$(printf '%s\n' "${'$'}vf" | awk "${'$'}vkprog")
            |		if [ -n "${'$'}newvf" ] && [ "${'$'}newvf" != "${'$'}vf" ]; then
            |			cache=$cacheDir/$stamp
            |			key=vulkan-scale-$(printf '%s' "${'$'}pixfmt" | tr -c 'A-Za-z0-9_.-' '_')
            |			if [ -f "${'$'}cache/${'$'}key.ok" ]; then
            |				gpu=1
            |			elif [ ! -f "${'$'}cache/${'$'}key.no" ]; then
            |				mkdir -p "${'$'}cache"
            |				limit=
            |				command -v timeout >/dev/null 2>&1 && limit="timeout $TEST_TIMEOUT_S"
            |				if ${'$'}limit ${'$'}android -nostdin -v error -init_hw_device vulkan=vk -filter_hw_device vk ${'$'}{decoder:+-c:v ${'$'}decoder} -i "${'$'}input" -frames:v 4 -vf "${'$'}newvf" -f null - </dev/null >/dev/null 2>&1; then
            |					: >"${'$'}cache/${'$'}key.ok"
            |					gpu=1
            |				else
            |					: >"${'$'}cache/${'$'}key.no"
            |				fi
            |			fi
            |		fi
            |	fi
            |fi
            |
            |inserted= prev=
            |for arg do
            |	shift
            |	if [ -n "${'$'}gpu" ]; then
            |		case ${'$'}prev in -vf|-filter:v) arg=${'$'}newvf ;; esac
            |	fi
            |	prev=${'$'}arg
            |	case ${'$'}arg in
            |	h264_v4l2m2m) arg=h264_mediacodec ;;
            |	hevc_v4l2m2m) arg=hevc_mediacodec ;;
            |	libfdk_aac) arg=aac ;;
            |	-i)
            |		if [ -z "${'$'}inserted" ]; then
            |			[ -n "${'$'}gpu" ] && set -- "$@" -init_hw_device vulkan=vk -filter_hw_device vk
            |			[ -n "${'$'}decoder" ] && set -- "$@" -c:v "${'$'}decoder"
            |			inserted=1
            |		fi
            |		;;
            |	esac
            |	set -- "$@" "${'$'}arg"
            |done
            |[ -n "${'$'}decoder" ] && echo "homedroid: decoding on the video engine with ${'$'}decoder" >&2
            |[ -n "${'$'}gpu" ] && echo "homedroid: scaling on the GPU with Vulkan" >&2
            |exec ${'$'}android "$@"
            |""".trimMargin()
    }
}
