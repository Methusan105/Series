#!/usr/bin/env python3
"""Write library.json: every show, season and episode in one file.

The pages are written for people; an app wants the same facts without 2,149
requests and without knowing the URL scheme. This walks the checkout, reads each
episode page's `<source>`, `<track>` and `og:image`, and emits:

    {"shows": [{"title", "poster", "seasons": [{"season", "episodes": [
        {"episode", "page", "sources": [...], "subtitle"}]}]}], "built": {...}}

Seasons are numbered from the folder, episodes from the file, and the season's
episode list is sorted numerically so 10 comes after 9 rather than after 1.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys

SOURCE_RE = re.compile(r'<source\b[^>]*\bsrc="([^"]+)"')
TRACK_RE = re.compile(r'<track\b[^>]*\bsrc="([^"]+)"')
POSTER_RE = re.compile(r'og:image"\s+content="([^"]+)"')
SEASON_DIR_RE = re.compile(r"^S(\d{2})$")
SKIP = {".git", ".github", "assets", "images", "subs-inbox"}


def probe(root: str, show: str, season: str, episode: str, page: str) -> dict | None:
    with open(page, encoding="utf-8", errors="replace") as handle:
        html = handle.read()
    sources = SOURCE_RE.findall(html)
    if not sources:
        return None
    track = TRACK_RE.search(html)
    return {
        "episode": int(episode),
        "page": "/".join((show, season, os.path.basename(page))),
        "sources": sources,
        "subtitle": track.group(1) if track and track.group(1) else None,
    }


def collect(root: str) -> dict:
    shows = []
    for show in sorted(os.listdir(root)):
        show_dir = os.path.join(root, show)
        if not os.path.isdir(show_dir) or show in SKIP or show.startswith("."):
            continue
        seasons = []
        poster = None
        for season in sorted(os.listdir(show_dir)):
            season_dir = os.path.join(show_dir, season)
            found = SEASON_DIR_RE.match(season)
            if not found or not os.path.isdir(season_dir):
                continue
            episodes = []
            for name in os.listdir(season_dir):
                base, extension = os.path.splitext(name)
                if extension != ".html" or not base.isdigit():
                    continue
                entry = probe(root, show, season, base, os.path.join(season_dir, name))
                if entry:
                    episodes.append(entry)
                if poster is None:
                    with open(os.path.join(season_dir, name), encoding="utf-8", errors="replace") as handle:
                        match = POSTER_RE.search(handle.read())
                        if match:
                            poster = match.group(1)
            if episodes:
                episodes.sort(key=lambda item: item["episode"])
                seasons.append({"season": int(found.group(1)), "episodes": episodes})
        if seasons:
            seasons.sort(key=lambda item: item["season"])
            shows.append({"title": show, "poster": poster, "seasons": seasons})
    return {"shows": shows}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".")
    parser.add_argument("--out", default="library.json")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    payload = collect(args.root)
    shows = payload["shows"]
    episodes = sum(len(season["episodes"]) for show in shows for season in show["seasons"])
    no_source = 0
    for show in shows:
        for season in show["seasons"]:
            for episode in season["episodes"]:
                if not episode["sources"]:
                    no_source += 1
    print(f"shows: {len(shows)}, seasons: {sum(len(s['seasons']) for s in shows)}, episodes: {episodes}")
    print(f"episodes with a source: {episodes - no_source}, with a subtitle: "
          f"{sum(1 for sh in shows for se in sh['seasons'] for ep in se['episodes'] if ep['subtitle'])}")
    if args.dry_run:
        return 0

    try:
        revision = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True
        ).stdout.strip()
    except Exception:
        revision = ""
    payload["built"] = {"revision": revision}

    with open(os.path.join(args.root, args.out), "w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=1)
        handle.write("\n")
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
