#!/usr/bin/env bash
# Print the source aria2 should use, with public trackers added to a magnet that
# carries none.
#
#   ./magnet-trackers.sh <magnet|http(s) url>
#
# The trackers come from $TRACKERS when it is set — a comma or newline separated
# list, or an http(s) URL to a list to fetch — and from trackers.txt beside this
# script otherwise. Yours wins outright rather than being added to: a list you
# keep is the one you meant, and a file in the repository is only the fallback.
#
# A magnet with no `tr=` is DHT-only: the only way to a peer is the routing
# table, and on a fresh runner that table is empty, so the job sits at 0B/0B
# until the stall clock kills it. Trackers turn that into trackers *and* DHT,
# which is the difference between a peer in seconds and twenty minutes of
# nothing. A link that already names its trackers is left exactly as it is, and
# so is a .torrent URL, which carries its own.
set -euo pipefail

link=${1:-}
[ -n "$link" ] || { printf 'error: nothing to resolve\n' >&2; exit 1; }

case $link in
  magnet:*) ;;
  *) printf '%s' "$link"; exit 0 ;;
esac

case $link in
  *\&tr=* | *\?tr=*)
    # Nothing is added: the trackers travelled with the magnet, and rewriting a
    # link that already has them is how a working announce URL gets mangled.
    printf 'trackers: came with the magnet, none added\n' >&2
    printf '%s' "$link"
    exit 0
    ;;
esac

here=$(cd -- "$(dirname -- "$0")" && pwd)

added=0
list=
source="the file"
if [ -n "${TRACKERS:-}" ]; then
  case $TRACKERS in
    http://* | https://*)
      list=$(curl -fsSL --max-time 30 -- "$TRACKERS") ||
        { printf 'error: could not fetch the tracker list from %s\n' "$TRACKERS" >&2; exit 1; }
      ;;
    *) list=$TRACKERS ;;
  esac
  source="your list"
else
  list=$(cat "$here/trackers.txt")
fi

# Commas, semicolons and whitespace are all separators: a list pasted from a
# client, a gist or a text box arrives in whichever of them it was written in.
while IFS= read -r tracker; do
  tracker=${tracker%%#*}
  tracker=${tracker//$'\r'/}
  tracker=$(printf '%s' "$tracker" | tr -d '[:space:]')
  case $tracker in ,* | \;*) tracker=${tracker#?} ;; esac
  [ -n "$tracker" ] || continue
  case $tracker in \#*) continue ;; esac
  # The announce URL is a value inside the magnet, so it has to go in encoded or
  # the `:` and `/` will be read as part of the query's own syntax.
  encoded=$(printf '%s' "$tracker" | jq -sRr @uri)
  case $link in
    *\?*) link="$link&tr=$encoded" ;;
    *) link="$link?tr=$encoded" ;;
  esac
  added=$((added + 1))
done <<<"$(printf '%s' "$list" | tr ',;' '\n')"

printf 'trackers: %d appended from %s\n' "$added" "$source" >&2
printf '%s' "$link"
