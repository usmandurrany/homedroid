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
            |# Hardware decoding: the MediaCodec decoder for the first input's video, unless the
            |# command already picks a decoder or $disableFile exists.
            |decoder=
            |if [ ! -e $disableFile ]; then
            |	input= prev= chosen=
            |	for arg do
            |		if [ "${'$'}prev" = -i ]; then input=${'$'}arg; break; fi
            |		case ${'$'}arg in
            |		-c:v|-c:v:0|-codec:v|-codec:v:0|-vcodec|-hwaccel) chosen=1 ;;
            |		esac
            |		prev=${'$'}arg
            |	done
            |	if [ -n "${'$'}input" ] && [ -z "${'$'}chosen" ]; then
            |		codec= profile= pixfmt=
            |		probe=$($ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,profile,pix_fmt -of default=noprint_wrappers=1 "${'$'}input" 2>/dev/null)
            |		nl='
            |'
            |		old_ifs=${'$'}IFS; IFS=${'$'}nl
            |		for line in ${'$'}probe; do
            |			case ${'$'}line in
            |			codec_name=*) codec=${'$'}{line#codec_name=} ;;
            |			profile=*) profile=${'$'}{line#profile=} ;;
            |			pix_fmt=*) pixfmt=${'$'}{line#pix_fmt=} ;;
            |			esac
            |		done
            |		IFS=${'$'}old_ifs
            |		case ${'$'}codec in
            |$cases
            |		esac
            |		if [ -n "${'$'}decoder" ]; then
            |			cache=$cacheDir/$stamp
            |			key=$(printf '%s-%s-%s' "${'$'}decoder" "${'$'}profile" "${'$'}pixfmt" | tr -c 'A-Za-z0-9_.-' '_')
            |			if [ -f "${'$'}cache/${'$'}key.ok" ]; then
            |				:
            |			elif [ -f "${'$'}cache/${'$'}key.no" ]; then
            |				decoder=
            |			else
            |				mkdir -p "${'$'}cache"
            |				limit=
            |				command -v timeout >/dev/null 2>&1 && limit="timeout $TEST_TIMEOUT_S"
            |				if ${'$'}limit ${'$'}android -nostdin -v error -c:v "${'$'}decoder" -i "${'$'}input" -frames:v 8 -f null - </dev/null >/dev/null 2>&1; then
            |					: >"${'$'}cache/${'$'}key.ok"
            |				else
            |					: >"${'$'}cache/${'$'}key.no"
            |					decoder=
            |				fi
            |			fi
            |		fi
            |	fi
            |fi
            |
            |inserted=
            |for arg do
            |	shift
            |	case ${'$'}arg in
            |	h264_v4l2m2m) arg=h264_mediacodec ;;
            |	hevc_v4l2m2m) arg=hevc_mediacodec ;;
            |	libfdk_aac) arg=aac ;;
            |	-i)
            |		if [ -n "${'$'}decoder" ] && [ -z "${'$'}inserted" ]; then
            |			set -- "$@" -c:v "${'$'}decoder"
            |			inserted=1
            |		fi
            |		;;
            |	esac
            |	set -- "$@" "${'$'}arg"
            |done
            |[ -n "${'$'}decoder" ] && echo "homedroid: decoding on the video engine with ${'$'}decoder" >&2
            |exec ${'$'}android "$@"
            |""".trimMargin()
    }
}
