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

encode() {
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "$1" | jq -sRr @uri
  elif command -v python3 >/dev/null 2>&1; then
    printf '%s' "$1" | python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.stdin.read(), safe=""))'
  else
    # Nothing here can encode, and a half-encoded announce URL is worse than a
    # refusal: say which tool is missing instead of shipping a broken magnet.
    printf 'error: neither jq nor python3 is here to encode %s\n' "$1" >&2
    exit 1
  fi
}
# Commas, semicolons and whitespace are all separators, but a comment has to die
# first: a `#` line that happens to contain a comma splits into a fragment that
# no longer starts with `#`, and prose about trackers then goes looking for a
# peer. So the file or list is read line by line, each line is cut at its `#`,
# and only what survives is split on the separators.
while IFS= read -r line; do
  line=${line%%#*}
  line=${line//$'\r'/}
  while IFS= read -r tracker; do
    tracker=$(printf '%s' "$tracker" | tr -d '[:space:]')
    [ -n "$tracker" ] || continue
    # The announce URL is a value inside the magnet, so it has to go in encoded or
    # the `:` and `/` will be read as part of the query's own syntax.
    encoded=$(encode "$tracker")
    case $link in
      *\?*) link="$link&tr=$encoded" ;;
      *) link="$link?tr=$encoded" ;;
    esac
    added=$((added + 1))
  done <<<"$(printf '%s' "$line" | tr ',;' '\n')"
done <<<"$list"

printf 'trackers: %d appended from %s\n' "$added" "$source" >&2
printf '%s' "$link"
