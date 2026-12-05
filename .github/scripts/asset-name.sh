#!/usr/bin/env bash
# Print the release asset name for a source file.
#
#   ./asset-name.sh "<source basename>" ["<show name>"]
#
# The name has to survive two things. `gh release upload` globs its arguments, so
# brackets and wildcards in a release pack's own name ("[Salieri] ... (1080P)")
# are read as patterns and the upload fails on a file that is right there. And the
# site addresses episodes by asset name, so where a season and an episode can be
# worked out the name should say so plainly: <show>.SxxExx.mp4.
#
# Seasons come from the file when it says SxxExx, and otherwise from the folder
# path the pack puts them in ("… S5 - …"). Episodes come from Exx, and otherwise
# from the number standing alone after a dash — "… - 04 (1080P)" — because the 5
# in S5 and the 1080 in the resolution are not episodes.
set -euo pipefail

base=${1:-}
show=${2:-}
[ -n "$base" ] || { printf 'error: no file name given\n' >&2; exit 1; }

stem=${base%.*}

# Digits only, or nothing: an empty capture turned into $((10#)) is a hard error
# in bash, and one bad file name should not fail a whole season.
number() {
  case ${1:-} in
    '' | *[!0-9]*) printf '' ;;
    *) printf '%02d' "$((10#$1))" ;;
  esac
}

season=
episode=

if [[ $stem =~ [Ss]([0-9]{1,2})[Ee]([0-9]{1,2}) ]]; then
  season=$(number "${BASH_REMATCH[1]}")
  episode=$(number "${BASH_REMATCH[2]}")
else
  # The season test runs first and its capture is read immediately: a second
  # [[ =~ ]] in the same expression would overwrite BASH_REMATCH.
  if [[ $base =~ [Ss](eason)?[[:space:]_.-]?([0-9]{1,2}) ]]; then
    season=$(number "${BASH_REMATCH[2]}")
  fi
  if [[ $stem =~ [[:space:]]-[[:space:]]([0-9]{1,3})([[:space:]]|$) ]]; then
    episode=$(number "${BASH_REMATCH[1]}")
  fi
fi

show_safe=$(printf '%s' "$show" |
  sed -e 's/[^A-Za-z0-9 ._-]//g' -e 's/[[:space:]]\{1,\}/./g' -e 's/^\.//' -e 's/\.$//')

if [ -n "$show_safe" ] && [ -n "$season" ] && [ -n "$episode" ]; then
  printf '%s.S%sE%s.mp4' "$show_safe" "$season" "$episode"
  exit 0
fi

# Nothing to number it by: keep what the pack calls it, minus everything that is
# not a letter, digit, dot, dash or underscore, and without runs of separators.
name=$(printf '%s' "$stem" |
  sed -e 's/[^A-Za-z0-9._-]\+/./g' -e 's/[.-]\{2,\}/./g' -e 's/^\.//' -e 's/\.$//')
printf '%s.mp4\n' "$name"
