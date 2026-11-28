#!/usr/bin/env python3
"""Bring your own subtitles into the site.

Point this at a folder of subtitle files — or a zip of them — and it matches each
one to an episode page by the `S01E04` in its name, converts it to WebVTT and
writes it where the site expects it. Whatever it cannot match it prints, so a
misnamed file is visible instead of silently dropped. Run `wire-tracks.py`
afterwards (this does it for you unless you pass --no-wire) to point the pages at
the new files.

.accepted formats: .srt, .ass, .ssa, .vtt, plus .zip archives of those.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
import zipfile

EPISODE_RE = re.compile(r"S(?P<season>\d{1,2})[. _-]?E(?P<episode>\d{1,3})", re.I)
ALT_RE = re.compile(r"(?<!\d)(?P<season>\d{1,2})x(?P<episode>\d{1,3})(?!\d)", re.I)
TIMING_RE = re.compile(
    r"^\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*"
    r"(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$"
)
SUBTITLE_EXT = {".srt", ".ass", ".ssa", ".vtt"}


def normalize(text: str) -> str:
    return re.sub(r"[^a-z0-9]", "", text.lower())


def find_show_dir(root: str, show: str) -> str | None:
    wanted = normalize(show)
    if not wanted:
        return None
    candidates = [
        name
        for name in os.listdir(root)
        if os.path.isdir(os.path.join(root, name)) and not name.startswith(".")
    ]
    for name in candidates:
        if normalize(name) == wanted:
            return name
    for name in candidates:
        other = normalize(name)
        if other and (other in wanted or wanted in other):
            return name
    return None


def split_name(path: str) -> tuple[str, int, int] | None:
    stem = os.path.splitext(os.path.basename(path))[0]
    match = EPISODE_RE.search(stem) or ALT_RE.search(stem)
    if not match:
        return None
    show = stem[: match.start()].strip(" ._-[]()")
    if not show:
        return None
    return show, int(match.group("season")), int(match.group("episode"))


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
                os.path.join(base, name)
                for base, _, names in os.walk(source)
                for name in names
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
        parsed = split_name(path)
        if not parsed:
            unmatched.append(f"{os.path.basename(path)} (no S01E04 in the name)")
            continue
        show, season, episode = parsed
        show_dir = find_show_dir(args.root, show)
        if not show_dir:
            unmatched.append(f"{os.path.basename(path)} (no show folder for {show!r})")
            continue
        season_dir = os.path.join(args.root, show_dir, f"S{season:02d}")
        page = os.path.join(season_dir, f"{episode}.html")
        if not os.path.exists(page):
            unmatched.append(f"{os.path.basename(path)} ({show_dir} has no episode {episode})")
            continue
        stem = f"{show_dir.replace(' ', '.')}.S{season:02d}E{episode:02d}"
        target = os.path.join(season_dir, "Subs", stem + ".vtt")
        if os.path.exists(target) and not args.force:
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
        print(f"wrote {os.path.relpath(target, args.root)}")
        written += 1

    if not args.no_wire and not args.dry_run:
        subprocess.run(
            [sys.executable, os.path.join(os.path.dirname(__file__), "wire-tracks.py"), "--root", args.root],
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
