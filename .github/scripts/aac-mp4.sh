#!/usr/bin/env bash
# Remux a video into an MP4 that carries AAC audio, without re-encoding video.
#
#   ./aac-mp4.sh <input> <output> [--keep <spec>] [--drop <spec>] [--dry-run]
#                [--skip-when-done] [--max-bytes <n>]
#
# --dry-run prints the same per-track report and stops before ffmpeg runs, so
# the tracks can be listed and chosen from before anything is converted.
# --skip-when-done exits early with a "noop:" line when the input is already an
# MP4 whose audio is all AAC and no track selection was requested, which is what
# makes replacing an asset in place idempotent instead of re-uploading it on
# every run. A run that asks for particular tracks still remuxes.
#
# Audio policy, decided per track:
#   aac            -> stream copy, bit-for-bit
#   anything else  -> transcode to AAC at a bitrate that follows the channel
#                     count, keeping the channels (downmixed to 5.1 only above
#                     eight channels, which is all AAC can hold)
#
# <spec> is a comma-separated list of selectors, each anchored to one attribute
# so a short code can never be mistaken for part of a title:
#   all             every track (what --keep defaults to)
#   <number>        the track at that index, as numbered in the report below
#   <language>      tracks whose language tag equals that code (und = untagged)
#   title:<text>    tracks whose title contains <text>, e.g. title:commentary
#   default         tracks the source marks as default
#
# --keep narrows the output to the union of its selectors; --drop then removes
# the union of its selectors from whatever is left. A selector that matches no
# track is an error rather than a silent no-op. Surviving tracks keep their
# input order, language tag and default flag, so one dub stays the default.
#
# --max-bytes caps the output. The video is copied while it fits, because a
# remux loses nothing and takes seconds; only when the result is over the cap is
# the video re-encoded, at a bitrate computed from the file's own length and the
# room the audio leaves. That is a real re-encode of every frame — slower, and it
# costs some quality — but a file that cannot be uploaded is worth less than one
# that can. Ten-bit sources come out as 8-bit H.264 on that path, because
# mainline x264 is 8-bit and the cap is the reason the path exists at all.
#
# MP4 has no per-track title field, so track titles cannot come across; the
# report says which track held what. Subtitles and font attachments are dropped:
# MP4 cannot carry PGS or SSA, and keeping only the ones it could would silently
# lose the rest.
set -euo pipefail

die() { printf 'error: %s\n' "$*" >&2; exit 1; }

[ "$#" -ge 2 ] || die "usage: $0 <input> <output> [--keep <spec>] [--drop <spec>]"
in=$1
out=$2
shift 2

keep=all
drop=
dry_run=0
skip_when_done=0
max_bytes=0
while [ "$#" -gt 0 ]; do
  case $1 in
    --keep) keep=${2:-} && shift 2 ;;
    --drop) drop=${2:-} && shift 2 ;;
    --dry-run) dry_run=1 && shift ;;
    --skip-when-done) skip_when_done=1 && shift ;;
    --max-bytes) max_bytes=${2:-0} && shift 2 ;;
    *) die "unknown option: $1" ;;
  esac
done
[ -n "$keep" ] || keep=all

[ -f "$in" ] || die "no such file: $in"

probe=$(ffprobe -v error -show_streams -show_format -of json -- "$in")
container=$(jq -r '.format.format_name // ""' <<<"$probe")

video_codec=$(jq -r '[.streams[] | select(.codec_type == "video" and ((.disposition.attached_pic // 0) == 0))][0].codec_name // empty' <<<"$probe")
[ -n "$video_codec" ] || die "$in has no video stream, so there is nothing to remux"
case $video_codec in
  h264 | hevc | av1) ;;
  *) die "$in carries $video_codec video, which the MP4 container cannot hold; keep it in Matroska instead" ;;
esac

# "-" stands in for a missing tag: read(1) treats a tab as IFS whitespace, so an
# empty field would collapse and shift every column after it.
audio=$(jq -r '[.streams[] | select(.codec_type == "audio")] | to_entries[] |
  [.key, .value.codec_name, (.value.channels // 2), (.value.tags.language // "-"),
   (.value.tags.title // "-"), ((.value.disposition.default // 0) | tostring)] | @tsv' <<<"$probe")
[ -n "$audio" ] || die "$in has no audio stream, so there is nothing to convert"

declare -a idx=() codecs=() chans=() langs=() titles=() flags=()
mapfile -t rows <<<"$audio"
for row in "${rows[@]}"; do
  IFS=$'\t' read -r i c n l t f <<<"$row"
  idx+=("$i")
  codecs+=("$c")
  chans+=("$n")
  langs+=("${l/#-/und}")
  titles+=("$t")
  flags+=("$f")
done

matches() {
  local token=${1,,} index=$2 language=${3,,} title=${4,,} is_default=$5
  case $token in
    all) return 0 ;;
    default) [ "$is_default" = 1 ] && return 0 || return 1 ;;
  esac
  if [[ $token =~ ^[0-9]+$ ]]; then
    [ "$token" = "$index" ] && return 0 || return 1
  fi
  if [[ $token == title:* ]]; then
    [[ $title == *"${token#title:}"* ]] && return 0 || return 1
  fi
  [ "$token" = "$language" ]
}

declare -a keep_tokens=() drop_tokens=()
read_spec() {
  printf '%s' "$1" | tr ',' '\n' | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' | grep -v '^$' || true
}
mapfile -t keep_tokens < <(read_spec "$keep")
mapfile -t drop_tokens < <(read_spec "$drop")

for token in "${keep_tokens[@]}" "${drop_tokens[@]}"; do
  if [ "${token,,}" = title: ]; then
    die "empty selector 'title:': give it a title fragment, e.g. title:commentary"
  fi
done

join() { local IFS=,; printf '%s' "$*"; }
keep_desc=$(join "${keep_tokens[@]}")
drop_desc=$(join "${drop_tokens[@]}")

# Every selector must hit something: a typo would otherwise quietly keep all
# tracks (or drop none) and, with removal enabled, cost the source file.
declare -A keep_hits=() drop_hits=()
inventory=
for i in "${!idx[@]}"; do
  inventory+="${idx[$i]}:${langs[$i]}[${titles[$i]/#-/${langs[$i]}}] "
done
for token in "${keep_tokens[@]}"; do
  for i in "${!idx[@]}"; do
    if matches "$token" "${idx[$i]}" "${langs[$i]}" "${titles[$i]}" "${flags[$i]}"; then
      keep_hits[$token]=1
      break
    fi
  done
  [ "${keep_hits[$token]:-}" = 1 ] || die "keep=$token matches no audio track; tracks are: $inventory (title:<text> matches a title)"
done
for token in "${drop_tokens[@]}"; do
  for i in "${!idx[@]}"; do
    if matches "$token" "${idx[$i]}" "${langs[$i]}" "${titles[$i]}" "${flags[$i]}"; then
      drop_hits[$token]=1
      break
    fi
  done
  [ "${drop_hits[$token]:-}" = 1 ] || die "drop=$token matches no audio track; tracks are: $inventory (title:<text> matches a title)"
done

# Skipping an in-place asset is only "nothing to do" when no track selection was
# asked for: an all-AAC MP4 still needs a remux if the run was told to drop or
# keep particular tracks. Selectors are validated above, so a typo still fails.
if [ "$skip_when_done" = 1 ] && [ "$dry_run" = 0 ] && [[ $container == *mp4* ]] &&
  [ "$keep_desc" = all ] && [ -z "$drop_desc" ]; then
  unconverted=0
  for c in "${codecs[@]}"; do
    [ "$c" = aac ] || unconverted=1
  done
  if [ "$unconverted" = 0 ]; then
    printf 'noop: %s is already an AAC MP4, nothing to convert\n' "$in"
    exit 0
  fi
fi

in_keep() { local token; for token in "${keep_tokens[@]}"; do matches "$token" "$@" && return 0; done; return 1; }
in_drop() { local token; for token in "${drop_tokens[@]}"; do matches "$token" "$@" && return 0; done; return 1; }

printf 'video: %s (copied)\n' "$video_codec"

# error, not warning: the source's PGS subtitle streams cannot go into MP4 and are
# dropped on purpose, and the demuxer complains about them on every open.
declare -a args=(-nostdin -hide_banner -loglevel error -y -i "$in" -map 0:V:0)
declare -a video_args=(-c:v copy)
if [ "$video_codec" = hevc ]; then
  # Matroska tags HEVC as hev1, which QuickTime and Safari refuse in MP4.
  video_args+=(-tag:v hvc1)
fi

declare -a per_stream=()
out_audio_bps=0
tracks=0
kept=0
claimed_default=0
for i in "${!idx[@]}"; do
  index=${idx[$i]}
  codec=${codecs[$i]}
  channels=${chans[$i]}
  language=${langs[$i]}
  title=${titles[$i]}
  if [ "$title" = - ]; then
    label=$language
  else
    label=$title
  fi

  if ! in_keep "$index" "$language" "$title" "${flags[$i]}"; then
    printf 'audio %d: %-9s %-4s %-4s %-24s dropped (keep=%s did not match)\n' \
      "$index" "$codec" "${channels}ch" "$language" "[$label]" "$keep_desc"
    continue
  fi
  if in_drop "$index" "$language" "$title" "${flags[$i]}"; then
    printf 'audio %d: %-9s %-4s %-4s %-24s dropped (drop=%s matched)\n' \
      "$index" "$codec" "${channels}ch" "$language" "[$label]" "$drop_desc"
    continue
  fi

  args+=(-map "0:a:$index")
  if [ "$codec" = aac ]; then
    per_stream+=(-c:a:"$tracks" copy)
    copied_bps=$(jq -r --arg i "$index" '.streams[] | select(.codec_type == "audio" and (.index | tostring) == $i) | (.bit_rate // "0")' <<<"$probe" | head -1)
    out_audio_bps=$((out_audio_bps + ${copied_bps:-0}))
    [ "${copied_bps:-0}" -gt 0 ] || out_audio_bps=$((out_audio_bps + 160000))
    conversion="copy"
  else
    if [ "$channels" -le 2 ]; then
      bitrate=160k
    elif [ "$channels" -le 6 ]; then
      bitrate=256k
    else
      bitrate=384k
    fi
    per_stream+=(-c:a:"$tracks" aac -b:a:"$tracks" "$bitrate")
    out_audio_bps=$((out_audio_bps + ${bitrate%k} * 1000))
    if [ "$channels" -gt 8 ]; then
      per_stream+=(-ac:a:"$tracks" 6)
      conversion="aac $bitrate (downmixed 5.1 from $codec ${channels}ch)"
    else
      conversion="aac $bitrate (from $codec ${channels}ch)"
    fi
  fi
  if [ "${flags[$i]}" = 1 ] && [ "$claimed_default" = 0 ]; then
    per_stream+=(-disposition:a:"$tracks" default)
    claimed_default=1
  else
    per_stream+=(-disposition:a:"$tracks" 0)
  fi
  printf 'audio %d: %-9s %-4s %-4s %-24s %s -> out %d\n' \
    "$index" "$codec" "${channels}ch" "$language" "[$label]" "$conversion" "$tracks"
  tracks=$((tracks + 1))
  kept=$((kept + 1))
done

[ "$kept" -gt 0 ] || die "keep=$keep_desc drop=${drop_desc:-none} leaves no audio track in $in"

if [ "$dry_run" = 1 ]; then
  printf 'dry run: %d of %d track(s) would be kept, nothing written\n' "$kept" "${#idx[@]}"
  exit 0
fi

render() {
  local target=$1
  shift
  ffmpeg "${args[@]}" "$@" "${per_stream[@]}" \
    -map_metadata 0 -map_chapters 0 -movflags +faststart -- "$target"
  [ -s "$target" ] || die "ffmpeg produced no output for $in"
}

render "$out" "${video_args[@]}"
how="copied $video_codec"
size=$(stat -c%s -- "$out")

# Over the cap, the video is re-encoded to fit it. The budget is the cap minus
# what the kept audio is already spending, spread across the file's own length; a
# bit is left for the container. Two attempts, the second at 85% of the first,
# because an encoder lands near its target and not on it.
if [ "$max_bytes" -gt 0 ] && [ "$size" -ge "$max_bytes" ]; then
  # Seconds, without the decimal: the budget is arithmetic below, and ffprobe
  # answers 10.023000.
  seconds=$(jq -r '.format.duration // "0"' <<<"$probe")
  seconds=${seconds%%.*}
  case $seconds in
    '' | *[!0-9]*) die "$in has no readable duration, so a bitrate that fits $max_bytes bytes cannot be computed" ;;
  esac
  [ "$seconds" -gt 0 ] ||
    die "$in has no readable duration, so a bitrate that fits $max_bytes bytes cannot be computed"
  # What the output audio spends — the kept tracks at the bitrate they were
  # written with, not every stream in the source. A season that ships 24-bit PCM
  # in two languages spends about 10 Mbps on audio it mostly will not keep, and
  # charging the video for that is how a 2.5 GB episode got a 1009 kbps picture.
  audio_bps=$out_audio_bps
  [ "${audio_bps:-0}" -gt 0 ] || audio_bps=$((tracks * 160000))

  vb=$(( (max_bytes * 8 * 99 / 100 - audio_bps * seconds) / seconds / 1000 ))
  [ "$vb" -ge 150 ] || die "$in cannot fit in $max_bytes bytes without going below 150 kbps of video"
  video_bps=$(jq -r '[.streams[] | select(.codec_type == "video")][0].bit_rate // "0"' <<<"$probe")
  if [ "${video_bps:-0}" -gt 0 ] && [ $((vb * 1000)) -gt "$video_bps" ]; then
    vb=$((video_bps / 1000))
  fi

  # Two passes, because the ask is "as close to the cap as it will go" and a
  # single ABR pass undershoots on easy content — which is how a file meant for
  # 2 GiB arrived at 1.1. The first pass measures how the encoder actually spends,
  # the second spends it, and if the result still misses the target the bitrate is
  # corrected from what it produced rather than from what it was asked for.
  passlog=$(mktemp -d)/x264
  attempt=1
  while :; do
    printf 'over cap: %d bytes, encoding %s video at %d kbps, pass %d (attempt %d)\n' \
      "$size" "$video_codec" "$vb" 2 "$attempt"
    ffmpeg "${args[@]}" -c:v libx264 -preset medium -pix_fmt yuv420p \
      -b:v "${vb}k" -maxrate "$((vb * 3 / 2))k" -bufsize "$((vb * 2))k" \
      -pass 1 -passlogfile "$passlog" -an -sn -f null /dev/null
    render "$out" -c:v libx264 -preset medium -pix_fmt yuv420p \
      -b:v "${vb}k" -maxrate "$((vb * 3 / 2))k" -bufsize "$((vb * 2))k" \
      -pass 2 -passlogfile "$passlog"
    size=$(stat -c%s -- "$out")
    how="re-encoded h264 at ${vb} kbps, two passes"

    if [ "$size" -ge "$max_bytes" ]; then
      if [ "$attempt" -ge 3 ]; then
        die "$out is still $size bytes after $attempt encodes, over the $max_bytes byte cap"
      fi
      # Over the cap: the correction is proportional, with a little air.
      vb=$((vb * max_bytes / size * 92 / 100))
    elif [ "$size" -lt $((max_bytes * 92 / 100)) ]; then
      if [ "$attempt" -ge 3 ]; then break; fi
      # Under it by more than rounding: raise the bitrate by the ratio it missed
      # by, stopping short of the cap rather than at it.
      vb=$((vb * max_bytes / size * 97 / 100))
    else
      # Within 8% under the cap, which for a 2 GiB target is 160 MB of headroom
      # and about as near as an encoder can be asked to land.
      break
    fi
    if [ "$vb" -lt 150 ]; then
      die "$in cannot fit in $max_bytes bytes without going below 150 kbps of video"
    fi
    attempt=$((attempt + 1))
  done
  rm -rf "$(dirname -- "$passlog")"
fi

after=$(ffprobe -v error -show_streams -show_format -of json -- "$out")
out_codec=$(jq -r '[.streams[] | select(.codec_type == "video")][0].codec_name // empty' <<<"$after")
out_audio=$(jq -r '[.streams[] | select(.codec_type == "audio") | .codec_name] | join(" ")' <<<"$after")
non_aac=$(jq -r '[.streams[] | select(.codec_type == "audio" and .codec_name != "aac")] | length' <<<"$after")
out_tracks=$(jq -r '[.streams[] | select(.codec_type == "audio")] | length' <<<"$after")
out_seconds=$(jq -r '.format.duration // "0"' <<<"$after")

# A copied stream must be the stream that went in; a re-encode is allowed to be
# H.264, but it must still be the same picture, so the length is what is checked.
case $how in
  copied*) [ "$out_codec" = "$video_codec" ] || die "video came out as $out_codec, expected $video_codec" ;;
  *) awk -v a="$seconds" -v b="$out_seconds" \
       'BEGIN { d = a - b; if (d < 0) d = -d; exit (a > 0 && d / a > 0.01) ? 1 : 0 }' ||
       die "the re-encode runs $out_seconds s against $seconds s in the source" ;;
esac
[ "$out_tracks" = "$tracks" ] || die "output has $out_tracks audio tracks, expected $tracks"
[ "$non_aac" = 0 ] || die "output still carries non-AAC audio: $out_audio"

printf 'ok: %s -> %s (%s, %d audio: %s, %s bytes)\n' \
  "$in" "$out" "$how" "$tracks" "$out_audio" "$size"
