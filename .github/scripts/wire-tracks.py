#!/usr/bin/env python3
"""Make every episode page carry a subtitle track for the VTT sitting beside it.

The site stores subtitles as `<Show>/S01/Subs/<Asset>.vtt` and points each episode
page at them with a hand-written `<track>` element. Files arrive before pages are
wired up, so this walks the checkout, pairs each VTT with its page and inserts the
missing element right under the page's `<source>`. `--prune` also drops tracks
whose file never arrived, which is how pages for missing episodes stay honest.
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import urllib.parse

SUBS_RE = re.compile(r"^(?P<show>.+?)[.-]S(?P<season>\d{2})E(?P<episode>\d{2})(?:-\d+)?\.vtt$")
TIMING_RE = re.compile(
    r"^\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*"
    r"(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$"
)
TRACK_RE = re.compile(r'^\s*<track\b[^>]*\bsrc="(?P<src>[^"]+)"[^>]*>\s*$')
SOURCE_RE = re.compile(r'^\s*<source\b')


def normalize(text: str) -> str:
    return re.sub(r"[^a-z0-9]", "", text.lower())


def srt_to_vtt(text: str) -> str:
    out = ["WEBVTT", ""]
    for line in (line.rstrip("\r") for line in text.splitlines()):
        match = TIMING_RE.match(line)
        if match:
            start = f"{match.group(1).zfill(2)}:{match.group(2)}:{match.group(3)}.{match.group(4).ljust(3, '0')}"
            end = f"{match.group(5).zfill(2)}:{match.group(6)}:{match.group(7)}.{match.group(8).ljust(3, '0')}"
            out.append(f"{start} --> {end}{match.group(9)}")
        elif re.match(r"^\s*\d+\s*$", line) and out[-1] == "":
            continue
        else:
            out.append(line)
    return "\n".join(out).rstrip() + "\n"


def track_for(root: str, show: str, season: str, vtt_name: str) -> str:
    path = "/".join(
        urllib.parse.quote(part) for part in (show, season, "Subs", vtt_name)
    )
    return (
        '      <track kind="subtitles" '
        f'src="https://raw.githubusercontent.com/Methusan105/Series/main/{path}" '
        'srclang="en" label="English" default>'
    )


def convert_srt(root: str) -> int:
    converted = 0
    for show in sorted(os.listdir(root)):
        show_dir = os.path.join(root, show)
        if not os.path.isdir(show_dir) or show.startswith(".") or show in {"assets", "images"}:
            continue
        for season in sorted(os.listdir(show_dir)):
            subs_dir = os.path.join(show_dir, season, "Subs")
            if not os.path.isdir(subs_dir):
                continue
            for name in sorted(os.listdir(subs_dir)):
                if not name.lower().endswith(".srt"):
                    continue
                source = os.path.join(subs_dir, name)
                target = os.path.join(subs_dir, name[:-4] + ".vtt")
                with open(source, encoding="utf-8-sig", errors="replace") as handle:
                    body = srt_to_vtt(handle.read())
                if not os.path.exists(target):
                    with open(target, "w", encoding="utf-8") as handle:
                        handle.write(body)
                    converted += 1
                os.remove(source)
    return converted


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--prune", action="store_true", help="drop tracks with no VTT on disk")
    args = parser.parse_args()

    added = pruned = 0
    converted = convert_srt(args.root)
    for show in sorted(os.listdir(args.root)):
        show_dir = os.path.join(args.root, show)
        if not os.path.isdir(show_dir) or show.startswith(".") or show in {"assets", "images"}:
            continue
        for season in sorted(os.listdir(show_dir)):
            if not re.fullmatch(r"S\d{2}", season):
                continue
            subs_dir = os.path.join(show_dir, season, "Subs")
            if not os.path.isdir(subs_dir):
                continue
            for vtt in sorted(os.listdir(subs_dir)):
                match = SUBS_RE.match(vtt)
                if not match:
                    continue
                named = normalize(match.group("show"))
                folder = normalize(show)
                if named not in folder and folder not in named:
                    continue
                page = os.path.join(show_dir, season, f"{int(match.group('episode'))}.html")
                if not os.path.exists(page):
                    continue
                with open(page, encoding="utf-8") as handle:
                    lines = handle.read().split("\n")
                wanted = track_for(args.root, show, season, vtt)
                if any(TRACK_RE.match(line) for line in lines):
                    continue
                replaced = False
                for index, line in enumerate(lines):
                    if SOURCE_RE.match(line):
                        lines.insert(index + 1, wanted)
                        replaced = True
                        break
                if not replaced:
                    print(f"warn: {page} has no <source> line to sit under")
                    continue
                with open(page, "w", encoding="utf-8") as handle:
                    handle.write("\n".join(lines))
                added += 1

    if args.prune:
        for show in sorted(os.listdir(args.root)):
            show_dir = os.path.join(args.root, show)
            if not os.path.isdir(show_dir) or show in {"assets", "images"}:
                continue
            for season in sorted(os.listdir(show_dir)):
                if not re.fullmatch(r"S\d{2}", season):
                    continue
                for page in sorted(os.listdir(os.path.join(show_dir, season))):
                    if not page.endswith(".html") or not page[:-5].isdigit():
                        continue
                    path = os.path.join(show_dir, season, page)
                    with open(path, encoding="utf-8") as handle:
                        lines = handle.read().split("\n")
                    kept = []
                    changed = False
                    for line in lines:
                        match = TRACK_RE.match(line)
                        if match:
                            name = os.path.basename(urllib.parse.unquote(match.group("src")))
                            if not os.path.exists(os.path.join(show_dir, season, "Subs", name)):
                                changed = True
                                pruned += 1
                                continue
                        kept.append(line)
                    if changed:
                        with open(path, "w", encoding="utf-8") as handle:
                            handle.write("\n".join(kept))

    print(f"tracks added: {added}, tracks pruned: {pruned}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
