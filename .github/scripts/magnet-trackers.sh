#!/usr/bin/env bash
# Print the source aria2 should use, with public trackers added to a magnet that
# carries none.
#
#   ./magnet-trackers.sh <magnet|http(s) url>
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
  *\&tr=* | *\?tr=*) printf '%s' "$link"; exit 0 ;;
esac

here=$(cd -- "$(dirname -- "$0")" && pwd)
while IFS= read -r tracker; do
  [ -n "$tracker" ] || continue
  case $tracker in \#*) continue ;; esac
  # The announce URL is a value inside the magnet, so it has to go in encoded or
  # the `:` and `/` will be read as part of the query's own syntax.
  encoded=$(printf '%s' "$tracker" | jq -sRr @uri)
  case $link in
    *\?*) link="$link&tr=$encoded" ;;
    *) link="$link?tr=$encoded" ;;
  esac
done <"$here/trackers.txt"

printf '%s' "$link"
