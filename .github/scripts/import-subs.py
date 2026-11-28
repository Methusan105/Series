#!/usr/bin/env python3
"""Bring your own subtitles into the site.

Point this at a folder of subtitle files — or a zip of them — and it works out
which show, season and episode each one belongs to, converts it to WebVTT and
writes it where the site expects it, then wires the page. Whatever it cannot
place is printed by name, so a misnamed file is visible instead of dropped.

Accepted: .srt, .ass, .ssa, .vtt, plus .zip archives of those.

How a file is placed, in order:

1. `S01E04` or `1x04` in the file name gives season and episode, and the text
   before it names the show (`Lucifer.S01E02.srt`).
2. A bare episode (`E04.srt`, `04.srt`) takes its show from the folder it sits
   in (`subs-inbox/Lucifer/E04.srt`), and its season from that folder if it is
   named `S02`, else from the show's only season when the show has just one.
3. If the name gives no show, or names one the site doesn't have, the enclosing
   folder is used instead, so `subs-inbox/The Boys/S02E04.srt` works too.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
import zipfile

SEASON_EPISODE_RE = re.compile(r"S(?P<season>\d{1,2})[. _-]?E(?P<episode>\d{1,3})", re.I)
CROSS_RE = re.compile(r"(?<!\d)(?P<season>\d{1,2})x(?P<episode>\d{1,3})(?!\d)", re.I)
BARE_EPISODE_RE = re.compile(r"(?:^|[^A-Za-z0-9])(?:E|EP|Episode)[. _-]?(?P<episode>\d{1,3})$", re.I)
NUMBER_RE = re.compile(r"^(?P<episode>\d{1,3})$")
SEASON_DIR_RE = re.compile(r"^S(?P<season>\d{1,2})$", re.I)
TIMING_RE = re.compile(
    r"^\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*"
    r"(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$"
)
SUBTITLE_EXT = {".srt", ".ass", ".ssa", ".vtt"}


def normalize(text: str) -> str:
    return re.sub(r"[^a-z0-9]", "", text.lower())


def list_shows(root: str) -> list[str]:
    return [
        name
        for name in os.listdir(root)
        if os.path.isdir(os.path.join(root, name)) and not name.startswith(".")
    ]


def match_show(root: str, hint: str) -> str | None:
    wanted = normalize(hint)
    if not wanted:
        return None
    shows = list_shows(root)
    for name in shows:
        if normalize(name) == wanted:
            return name
    for name in shows:
        other = normalize(name)
        if other and (other in wanted or wanted in other):
            return name
    return None


def seasons_of(root: str, show: str) -> list[str]:
    return sorted(
        name
        for name in os.listdir(os.path.join(root, show))
        if SEASON_DIR_RE.match(name) and os.path.isdir(os.path.join(root, show, name))
    )


def probe(path: str) -> tuple[list[str], int | None, int | None]:
    """Return (show hints, season hint, episode) for one subtitle file."""
    stem = os.path.splitext(os.path.basename(path))[0]
    hints: list[str] = []
    match = SEASON_EPISODE_RE.search(stem) or CROSS_RE.search(stem)
    if match:
        prefix = stem[: match.start()].strip(" ._-[]()")
        if prefix:
            hints.append(prefix)
        season: int | None = int(match.group("season"))
        episode: int | None = int(match.group("episode"))
    else:
        bare = BARE_EPISODE_RE.search(stem) or NUMBER_RE.match(stem)
        season = None
        episode = int(bare.group("episode")) if bare else None

    # Folders name the show too: subs-inbox/Lucifer/S02/x.srt, and the parent of
    # the file itself for a bare episode.
    directory = os.path.dirname(os.path.abspath(path))
    for folder in (os.path.basename(directory), os.path.basename(os.path.dirname(directory))):
        if not folder:
            continue
        season_match = SEASON_DIR_RE.match(folder)
        if season_match and season is None:
            season = int(season_match.group("season"))
            continue
        hints.append(folder)
    return hints, season, episode


def place(root: str, path: str) -> tuple[str, str, str] | None:
    """Work out (show folder, season folder, page path) for one subtitle file."""
    hints, season, episode = probe(path)
    if episode is None:
        return None
    show = None
    for hint in hints:
        show = match_show(root, hint)
        if show:
            break
    if not show:
        return None

    seasons = seasons_of(root, show)
    if season is not None:
        name = f"S{season:02d}"
        if name in seasons:
            return show, name, os.path.join(root, show, name, f"{episode}.html")
        return None
    if len(seasons) == 1:
        return show, seasons[0], os.path.join(root, show, seasons[0], f"{episode}.html")
    return None


def srt_to_vtt(text: str) -> str:
    out = ["WEBVTT", ""]
    for line in (line.rstrip("\r") for line in text.splitlines()):
        match = TIMING_RE.match(line)
        if match:
            start = f"{match.group(1).zfill(2)}:{match.group(2)}:{match.group(3)}.{match.group(4).ljust(3, '0')}"
            end = f"{match.group(5).zfill(2)}:{match.group(6)}:{match.group(7)}.{match.group(8).ljust(3, '0')}"
            out.append(f"{start} --> {end}{match.group(9)}")
            continue
        if re.match(r"^\s*\d+\s*$", line) and out[-1] == "":
            continue
        out.append(line)
    return "\n".join(out).rstrip() + "\n"


def ass_to_vtt(path: str) -> str:
    with tempfile.TemporaryDirectory() as work:
        target = os.path.join(work, "out.vtt")
        result = subprocess.run(
            ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", path, target],
            capture_output=True,
            text=True,
        )
        if result.returncode != 0 or not os.path.exists(target):
            raise SystemExit(f"error: ffmpeg could not convert {path}: {result.stderr.strip()[:200]}")
        with open(target, encoding="utf-8", errors="replace") as handle:
            return handle.read()


def read_subtitle(path: str) -> str:
    extension = os.path.splitext(path)[1].lower()
    if extension in {".ass", ".ssa"}:
        return ass_to_vtt(path)
    with open(path, encoding="utf-8-sig", errors="replace") as handle:
        text = handle.read()
    return text if text.lstrip().startswith("WEBVTT") else srt_to_vtt(text)


def expand(sources: list[str]) -> list[str]:
    found: list[str] = []
    for source in sources:
        if os.path.isfile(source):
            paths = [source]
        else:
            paths = [
                os.path.join(base, name) for base, _, names in os.walk(source) for name in names
            ]
        for path in paths:
            if path.lower().endswith(".zip"):
                with zipfile.ZipFile(path) as archive:
                    for member in archive.namelist():
                        if os.path.splitext(member)[1].lower() in SUBTITLE_EXT:
                            target = os.path.join(
                                tempfile.mkdtemp(prefix="bysubs-"), os.path.basename(member)
                            )
                            with open(target, "wb") as handle:
                                handle.write(archive.read(member))
                            found.append(target)
            elif os.path.splitext(path)[1].lower() in SUBTITLE_EXT:
                found.append(path)
    return found


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", action="append", required=True, help="folder, zip or file")
    parser.add_argument("--root", default=".", help="site checkout root")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--no-wire", action="store_true", help="skip the page wiring pass")
    parser.add_argument("--force", action="store_true", help="replace a subtitle already there")
    args = parser.parse_args()

    written = skipped = 0
    unmatched: list[str] = []
    for path in sorted(expand(args.source)):
        name = os.path.basename(path)
        target_place = place(args.root, path)
        if not target_place:
            hints, season, episode = probe(path)
            detail = (
                f"tried show folders {'/'.join(hints) or '(none in the name)'}"
                f", season {season if season is not None else 'unknown'}"
                f", episode {episode if episode is not None else 'unknown'}"
            )
            unmatched.append(f"{name} ({detail})")
            continue
        show, season_dir, page = target_place
        episode = int(os.path.splitext(os.path.basename(page))[0])
        if not os.path.exists(page):
            unmatched.append(f"{name} ({show} has no episode page {season_dir}/{episode}.html)")
            continue
        stem = f"{show.replace(' ', '.')}.{season_dir}E{episode:02d}"
        target = os.path.join(args.root, show, season_dir, "Subs", stem + ".vtt")
        if os.path.exists(target) and not args.force:
            print(f"skip: {os.path.relpath(target, args.root)} already exists")
            skipped += 1
            continue
        body = read_subtitle(path)
        if args.dry_run:
            print(f"would write {os.path.relpath(target, args.root)}")
            written += 1
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as handle:
            handle.write(body)
        print(f"{name} -> {os.path.relpath(target, args.root)}")
        written += 1

    if not args.no_wire and not args.dry_run:
        subprocess.run(
            [
                sys.executable,
                os.path.join(os.path.dirname(__file__), "wire-tracks.py"),
                "--root",
                args.root,
            ],
            check=True,
        )

    print(f"imported: {written}, already present: {skipped}, unmatched: {len(unmatched)}")
    for line in unmatched:
        print(f"  unmatched: {line}")
    if unmatched and not (written or skipped):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
