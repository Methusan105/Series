#!/usr/bin/env python3
"""Rewrite every local asset URL in a staged site to carry this commit.

    ./stamp-assets.py <site directory>

Pages serves a site with a ten-minute cache and gives a project no way to set
its own headers, so the only way to ask a browser for a file that changed is to
ask for it under a name that changed. Doing that by hand means remembering to bump `?v=`
in two thousand pages, and forgetting costs a round of "it still looks the same".

The stamp is the current commit, applied to the staged copy only: what is in the
repository keeps whatever it says, and every deploy asks for a new name.
"""

import os
import pathlib
import re
import subprocess
import sys

# Same-origin only: a remote URL's version is not ours to rewrite.
PATTERN = re.compile(r'((?:href|src|data-src)=")(?!https?:)([^"]*?)\?v=[^"]*(")')


def _commit() -> str:
    try:
        return subprocess.check_output(
            ["git", "rev-parse", "--short", "HEAD"], text=True, stderr=subprocess.DEVNULL
        ).strip()
    except (OSError, subprocess.CalledProcessError):
        print("error: no commit to stamp with — set STAMP", file=sys.stderr)
        raise SystemExit(1)


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: stamp-assets.py <site directory>", file=sys.stderr)
        return 2

    root = pathlib.Path(argv[1])
    if not root.is_dir():
        print(f"error: {root} is not a directory", file=sys.stderr)
        return 1

    # The commit, unless one is handed in: a caller outside the checkout (or a
    # test) should not have to be a git repository to stamp a directory.
    stamp = os.environ.get("STAMP") or _commit()

    rewritten = 0
    pages = 0
    for page in root.rglob("*.html"):
        text = page.read_text(errors="replace")
        new, count = PATTERN.subn(
            lambda match: f"{match.group(1)}{match.group(2)}?v={stamp}{match.group(3)}",
            text,
        )
        if count:
            page.write_text(new)
            rewritten += count
            pages += 1

    print(f"stamped {rewritten} asset URL(s) across {pages} page(s) with {stamp}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
