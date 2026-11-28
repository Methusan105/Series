#!/usr/bin/env python3
"""Fetch one episode's English subtitles from OpenSubtitles into the site tree.

Given a release asset name such as `Supernatural.S05E12.mp4`, this finds the
matching show folder, resolves the season page, downloads the best English
subtitle OpenSubtitles offers for that episode, converts it to WebVTT and writes
it to `<Show>/S05/Subs/Supernatural.S05E12.vtt`. Wiring the file into the page is
`wire-tracks.py`'s job, so this stays a single download.

Quota matters: OpenSubtitles counts one download per file. A free account gets a
handful per day, VIP gets a thousand, so callers should keep `--sleep` at or
above a second and expect to run over several passes.
"""

from __future__ import annotations

import argparse
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

API = "https://api.opensubtitles.com/api/v1"
USER_AGENT = "SeriesSubsFetcher v1.0"
ASSET_RE = re.compile(
    r"^(?P<show>.+?)[. _]S(?P<season>\d{1,2})E(?P<episode>\d{1,3})(?:[. _]|$)", re.I
)


def normalize(text: str) -> str:
    return re.sub(r"[^a-z0-9]", "", text.lower())


def split_asset(asset: str) -> tuple[str, int, int]:
    match = ASSET_RE.match(asset)
    if not match:
        raise SystemExit(f"error: cannot read show, season and episode from {asset}")
    return (
        match.group("show").replace(".", " ").replace("_", " ").strip(),
        int(match.group("season")),
        int(match.group("episode")),
    )


def find_show_dir(root: str, show: str) -> str | None:
    wanted = normalize(show)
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


def request(method: str, path: str, *, key: str, token: str | None, body=None, params=None):
    url = API + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    data = None
    headers = {"Api-Key": key, "User-Agent": USER_AGENT, "Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=60) as response:
        payload = response.read()
    return json.loads(payload) if payload else {}


def rank(subtitle: dict) -> tuple:
    attributes = subtitle.get("attributes", {})
    features = attributes.get("features", {}) or {}
    return (
        1 if features.get("hearing_impaired") else 0,
        1 if (attributes.get("release") or "").lower().find("bluray") >= 0 else 0,
        -(attributes.get("download_count") or 0),
    )


def pick_file(payload: dict) -> tuple[int, str]:
    subtitles = payload.get("data") or []
    if not subtitles:
        raise SystemExit("missing: OpenSubtitles has no English subtitle for this episode")
    usable = [item for item in subtitles if (item.get("attributes", {}).get("files") or [])]
    if not usable:
        raise SystemExit("missing: every result came back without a downloadable file")
    best = sorted(usable, key=rank)[0]
    files = best["attributes"]["files"]
    release = (best["attributes"].get("release") or "").strip()
    return files[0]["file_id"], release


def fetch_text(link: str) -> str:
    req = urllib.request.Request(link, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=120) as response:
        payload = response.read()
    if payload[:2] == b"PK":
        with zipfile.ZipFile(io.BytesIO(payload)) as archive:
            names = [n for n in archive.namelist() if n.lower().endswith((".srt", ".vtt"))]
            if not names:
                raise SystemExit("missing: the downloaded archive holds no subtitle file")
            payload = archive.read(names[0])
    return payload.decode("utf-8-sig", errors="replace")


def to_vtt(text: str) -> str:
    if text.lstrip().startswith("WEBVTT"):
        return text
    lines = [line.rstrip("\r") for line in text.splitlines()]
    out = ["WEBVTT", ""]
    for line in lines:
        match = re.match(
            r"^\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*"
            r"(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$",
            line,
        )
        if match:
            start = f"{match.group(1).zfill(2)}:{match.group(2)}:{match.group(3)}.{match.group(4).ljust(3, '0')}"
            end = f"{match.group(5).zfill(2)}:{match.group(6)}:{match.group(7)}.{match.group(8).ljust(3, '0')}"
            out.append(f"{start} --> {end}{match.group(9)}")
            continue
        if re.match(r"^\s*\d+\s*$", line) and (not out or out[-1] == ""):
            continue
        out.append(line)
    return "\n".join(out).rstrip() + "\n"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--asset", required=True, help="release asset name, e.g. Show.S05E12.mp4")
    parser.add_argument("--root", default=".", help="site checkout root")
    parser.add_argument("--api-key", default=os.environ.get("OPENSUBTITLES_API_KEY", ""))
    parser.add_argument("--username", default=os.environ.get("OPENSUBTITLES_USERNAME", ""))
    parser.add_argument("--password", default=os.environ.get("OPENSUBTITLES_PASSWORD", ""))
    parser.add_argument("--sleep", type=float, default=1.5, help="seconds to wait before calling")
    parser.add_argument("--skip-existing", action="store_true", default=True)
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    if not args.api_key:
        raise SystemExit("error: OPENSUBTITLES_API_KEY is not set")

    show, season, episode = split_asset(args.asset)
    show_dir = find_show_dir(args.root, show)
    if not show_dir:
        raise SystemExit(f"error: no show folder in the site matches {show!r}")
    season_dir = os.path.join(args.root, show_dir, f"S{season:02d}")
    target = os.path.join(season_dir, "Subs", os.path.splitext(os.path.basename(args.asset))[0] + ".vtt")
    page = os.path.join(season_dir, f"{episode}.html")
    if not os.path.isdir(season_dir):
        raise SystemExit(f"error: no season folder for {show_dir} S{season:02d}")
    if os.path.exists(target) and not args.force:
        print(f"skip: {os.path.relpath(target, args.root)} already exists")
        return 0

    time.sleep(args.sleep)
    token = None
    if args.username and args.password:
        login = request(
            "POST", "/login", key=args.api_key, token=None,
            body={"username": args.username, "password": args.password},
        )
        token = login.get("token")
        if not token:
            raise SystemExit("error: OpenSubtitles rejected the account login")

    search = request(
        "GET", "/subtitles", key=args.api_key, token=token,
        params={
            "query": show,
            "season_number": season,
            "episode_number": episode,
            "languages": "en",
            "order_by": "download_count",
            "order_direction": "desc",
        },
    )
    file_id, release = pick_file(search)

    time.sleep(args.sleep)
    download = request("POST", "/download", key=args.api_key, token=token, body={"file_id": file_id})
    link = download.get("link")
    if not link:
        raise SystemExit("error: OpenSubtitles returned no download link")

    remaining = download.get("remaining")
    suffix = f" ({remaining} downloads left today)" if remaining is not None else ""
    if args.dry_run:
        print(f"would write {os.path.relpath(target, args.root)} from {release or 'unreleased'}{suffix}")
        return 0

    body = to_vtt(fetch_text(link))
    os.makedirs(os.path.dirname(target), exist_ok=True)
    with open(target, "w", encoding="utf-8") as handle:
        handle.write(body)
    wired = "page missing" if not os.path.exists(page) else "page ready for wiring"
    print(f"wrote {os.path.relpath(target, args.root)} from {release or 'unreleased'}{suffix}; {wired}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
