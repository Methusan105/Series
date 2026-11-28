#!/usr/bin/env python3
"""Fetch one episode's English subtitles into the site tree.

Given a release asset name such as `Supernatural.S05E12.mp4`, this finds the
matching show folder, resolves the season page, downloads the best English
subtitle either SubDL or OpenSubtitles offers for that episode, converts it to
WebVTT and writes it to `<Show>/S05/Subs/Supernatural.S05E12.vtt`. Wiring the
file into the page is `wire-tracks.py`'s job, so this stays a single download.

SubDL is the default because its free key allows 50 downloads a day, against the
couple of dozen OpenSubtitles grants a free account; with both keys set, a miss
on one provider falls through to the other. Callers should keep `--sleep` at or
above a second: a full library still takes days on a free key.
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

SUBDL_API = "https://api.subdl.com/api/v1"
SUBDL_DL = "https://dl.subdl.com"
OPENSUBTITLES_API = "https://api.opensubtitles.com/api/v1"
USER_AGENT = "SeriesSubsFetcher v1.0"
ASSET_RE = re.compile(
    r"^(?P<show>.+?)[. _]S(?P<season>\d{1,2})E(?P<episode>\d{1,3})(?:[. _]|$)", re.I
)


class Missing(Exception):
    """No subtitle for this episode on this provider."""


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


def urlopen(request: urllib.request.Request, timeout: int = 90) -> bytes:
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.read()
    except urllib.error.HTTPError as error:
        body = error.read().decode("utf-8", errors="replace")[:200]
        if error.code in (401, 403):
            raise SystemExit(f"error: provider rejected the API key ({error.code}): {body}")
        if error.code == 406 or "quota" in body.lower() or "limit" in body.lower():
            raise SystemExit(f"quota: provider download quota is used up ({error.code}): {body}")
        raise SystemExit(f"error: provider returned {error.code}: {body}")
    except urllib.error.URLError as error:
        raise SystemExit(f"error: cannot reach the provider: {error.reason}")


def unpack(payload: bytes) -> str:
    if payload[:2] == b"PK":
        with zipfile.ZipFile(io.BytesIO(payload)) as archive:
            names = [n for n in archive.namelist() if n.lower().endswith((".srt", ".vtt"))]
            if not names:
                raise Missing("the archive holds no subtitle file")
            payload = archive.read(names[0])
    return payload.decode("utf-8-sig", errors="replace")


def to_vtt(text: str) -> str:
    if text.lstrip().startswith("WEBVTT"):
        return text
    out = ["WEBVTT", ""]
    for line in (line.rstrip("\r") for line in text.splitlines()):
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
        if re.match(r"^\s*\d+\s*$", line) and out[-1] == "":
            continue
        out.append(line)
    return "\n".join(out).rstrip() + "\n"


def from_subdl(show: str, season: int, episode: int, key: str, sleep: float) -> tuple[str, str]:
    query = urllib.parse.urlencode(
        {
            "api_key": key,
            "film_name": show,
            "season_number": season,
            "episode_number": episode,
            "languages": "EN",
            "type": "tv",
            "subs_per_page": 30,
        }
    )
    request = urllib.request.Request(
        f"{SUBDL_API}/subtitles?{query}", headers={"User-Agent": USER_AGENT}
    )
    payload = json.loads(urlopen(request))
    if payload.get("status") is False:
        raise Missing(payload.get("error") or "SubDL rejected the search")
    results = [item for item in payload.get("subtitles") or [] if item.get("url")]
    if not results:
        raise Missing("SubDL has no English subtitle for this episode")
    best = results[0]
    time.sleep(sleep)
    archive = urllib.request.Request(
        SUBDL_DL + best["url"], headers={"User-Agent": USER_AGENT}
    )
    return unpack(urlopen(archive)), (best.get("release_name") or "").strip()


def opensubtitles_login(key: str, username: str, password: str) -> str | None:
    if not (username and password):
        return None
    body = json.dumps({"username": username, "password": password}).encode()
    request = urllib.request.Request(
        f"{OPENSUBTITLES_API}/login",
        data=body,
        headers={
            "Api-Key": key,
            "User-Agent": USER_AGENT,
            "Accept": "application/json",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    token = json.loads(urlopen(request)).get("token")
    if not token:
        raise SystemExit("error: OpenSubtitles rejected the account login")
    return token


def from_opensubtitles(
    show: str, season: int, episode: int, key: str, token: str | None, sleep: float
) -> tuple[str, str]:
    headers = {"Api-Key": key, "User-Agent": USER_AGENT, "Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    query = urllib.parse.urlencode(
        {
            "query": show,
            "season_number": season,
            "episode_number": episode,
            "languages": "en",
            "order_by": "download_count",
            "order_direction": "desc",
        }
    )
    search = json.loads(
        urlopen(urllib.request.Request(f"{OPENSUBTITLES_API}/subtitles?{query}", headers=headers))
    )
    usable = [
        item
        for item in search.get("data") or []
        if (item.get("attributes", {}).get("files") or [])
    ]
    if not usable:
        raise Missing("OpenSubtitles has no English subtitle for this episode")
    usable.sort(
        key=lambda item: (
            1 if (item["attributes"].get("features") or {}).get("hearing_impaired") else 0,
            -(item["attributes"].get("download_count") or 0),
        )
    )
    best = usable[0]
    release = (best["attributes"].get("release") or "").strip()
    time.sleep(sleep)
    body = json.dumps({"file_id": best["attributes"]["files"][0]["file_id"]}).encode()
    headers["Content-Type"] = "application/json"
    download = json.loads(
        urlopen(
            urllib.request.Request(
                f"{OPENSUBTITLES_API}/download", data=body, headers=headers, method="POST"
            )
        )
    )
    link = download.get("link")
    if not link:
        raise Missing("OpenSubtitles returned no download link")
    text = unpack(urlopen(urllib.request.Request(link, headers={"User-Agent": USER_AGENT})))
    remaining = download.get("remaining")
    if remaining is not None:
        release = f"{release} [{remaining} downloads left today]".strip()
    return text, release


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--asset", required=True, help="release asset name, e.g. Show.S05E12.mp4")
    parser.add_argument("--root", default=".", help="site checkout root")
    parser.add_argument("--provider", default="auto", choices=["auto", "subdl", "opensubtitles"])
    parser.add_argument("--subdl-key", default=os.environ.get("SUBDL_API_KEY", ""))
    parser.add_argument("--api-key", default=os.environ.get("OPENSUBTITLES_API_KEY", ""))
    parser.add_argument("--username", default=os.environ.get("OPENSUBTITLES_USERNAME", ""))
    parser.add_argument("--password", default=os.environ.get("OPENSUBTITLES_PASSWORD", ""))
    parser.add_argument("--sleep", type=float, default=1.5, help="seconds to wait before calling")
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    show, season, episode = split_asset(args.asset)
    show_dir = find_show_dir(args.root, show)
    if not show_dir:
        raise SystemExit(f"error: no show folder in the site matches {show!r}")
    season_dir = os.path.join(args.root, show_dir, f"S{season:02d}")
    if not os.path.isdir(season_dir):
        raise SystemExit(f"error: no season folder for {show_dir} S{season:02d}")
    target = os.path.join(
        season_dir, "Subs", os.path.splitext(os.path.basename(args.asset))[0] + ".vtt"
    )
    if os.path.exists(target) and not args.force:
        print(f"skip: {os.path.relpath(target, args.root)} already exists")
        return 0

    if args.provider == "auto":
        order = [name for name, key in (("subdl", args.subdl_key), ("opensubtitles", args.api_key)) if key]
    else:
        order = [args.provider]
    if not order:
        raise SystemExit("error: set SUBDL_API_KEY or OPENSUBTITLES_API_KEY")

    text = release = ""
    reasons = []
    for provider in order:
        try:
            if provider == "subdl":
                text, release = from_subdl(show, season, episode, args.subdl_key, args.sleep)
            else:
                token = opensubtitles_login(args.api_key, args.username, args.password)
                text, release = from_opensubtitles(
                    show, season, episode, args.api_key, token, args.sleep
                )
            break
        except Missing as miss:
            reasons.append(f"{provider}: {miss}")
            text = ""
    if not text:
        raise SystemExit("missing: " + "; ".join(reasons))

    rel = os.path.relpath(target, args.root)
    if args.dry_run:
        print(f"would write {rel} from {release or 'unreleased'}")
        return 0
    os.makedirs(os.path.dirname(target), exist_ok=True)
    with open(target, "w", encoding="utf-8") as handle:
        handle.write(to_vtt(text))
    print(f"wrote {rel} from {release or 'unreleased'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
