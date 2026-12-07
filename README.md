# Series

A static site for watching a personal TV library, published with GitHub Pages at
`https://methusan105.github.io/Series/`. There is no backend: the pages are HTML,
the videos are release assets, and progress lives in the browser plus a GitHub
gist.

## What is in here

```
index.html                  landing page, "pick up where you left off"
resumer.html                jumps to the episode you were last watching
sitemap.xml                 every episode page
player-app.js               player behaviour: shortcuts, progress, recovery
Playback.js                 device detection and SeriesAuth (progress storage)
<Show>/<Show>.html          the show's menu of seasons
<Show>/S01/1.html           one page per episode
<Show>/S01/Subs/*.vtt       subtitles, loaded by the episode page
assets/css, assets/js       styles and helpers
subs-inbox/                 drop subtitles here, see "Subtitles" below
.github/workflows           ingest, conversion, subtitle and deploy jobs
```

30 shows and 2,149 episode pages. Every page is written by hand or by
script and committed — nothing is generated at request time.

## How an episode plays

Each `<Show>/S##/<n>.html` page carries the video.js markup with a `<source>`
pointing at a GitHub release asset:

```html
<source src="https://github.com/Methusan105/Series/releases/download/SN2/Supernatural.S02E08.mp4" type="video/mp4" />
<track kind="subtitles" src="https://raw.githubusercontent.com/Methusan105/Series/main/Supernatural/S02/Subs/Supernatural.S02E08.vtt" srclang="en" label="English" default>
```

Videos come from releases, one tag per season (`SN1`–`SN10` for Supernatural,
`DS1`–`DS3` for Demon Slayer, and so on), with `Show.S##E##.mp4` inside. Subtitles
come from this repository over `raw.githubusercontent.com`, so a corrected `.vtt`
takes effect without a site rebuild — only the `<track>` markup needs one.

### Keyboard

| Key | Action |
| --- | --- |
| `Space` | Play / pause |
| `←` `→` | Seek 5 seconds |
| `↑` `↓` | Volume |
| `F` | Fullscreen |
| `M` | Mute |
| `C` | Subtitles |
| `N` / `P` | Next / previous episode |
| `R` | Refresh video, keeping your position |

The footer also has **Refresh Video**, which reloads the source and resumes where
you were; the player does the same on its own when a source dies. Progress is
saved continuously through `SeriesAuth`, which keeps it in the browser and, when
a gist id and token are configured, syncs it to a GitHub gist.

## Subtitles

`.vtt` files live in `<Show>/S##/Subs/`. Three ways they arrive:

- **Your own files** — drop them in `subs-inbox/` and push, or use *Add file →
  Upload files* on GitHub. The `Import subtitles from the inbox` workflow matches
  each file to its episode by the `S01E04` in its name (`.srt`, `.ass`, `.ssa`,
  `.vtt` and zips are accepted), converts to WebVTT, writes it into the right
  `Subs/` folder, wires the `<track>` and clears the inbox. Unmatched files are
  named in the run summary.
- **Transcription** — `Sync subtitles to video` runs faster-whisper against a
  release. `mode: align` fixes timings and keeps the existing text, `replace`
  rewrites the text, `missing` only creates subtitles that do not exist. `task:
  translate` forces English output for non-English audio.
- **Imported locally** — `.github/scripts/import-subs.py --source <folder>` does
  the same matching and conversion from a shell.

`.github/scripts/wire-tracks.py` is the pass that inserts a `<track>` for any
subtitle sitting beside a page, and `--prune` drops tracks whose file is gone. It
runs after every import so a file on disk is never stranded.

## Adding episodes

`Torrent into a release (MP4)` takes a magnet, lists its files with aria2c,
downloads one episode per matrix job with `--select-file`, remuxes it to MP4 with
`aac-mp4.sh`, uploads it to the release and deletes the source. Typical run:

```bash
gh workflow run torrent-ingest.yml --ref main \
  -f release_tag=SN6 \
  -f release_title="Supernatural S06" \
  -f torrent="magnet:?xt=urn:btih:..." \
  -f show_name=Supernatural \
  -f filter='S06E[0-9]{2}' \
  -f max_parallel=4 -f skip_existing=true -f keep_audio=eng
```

- `release_title` is the name shown on the release page; leave it empty and the
  title is the tag. It also retitles a release that already exists.
- `filter` is a regex over the torrent's file names; it is what keeps featurettes
  out of the release.
- `keep_audio` picks the audio track by language or index (`all` keeps every
  track), and the output is always H.265 video in an MP4 container.
- Each asset must stay under GitHub's 2 GiB limit; the workflow fails with the
  size rather than uploading something the release will reject.

For videos already in a release, `Convert release audio to AAC (MP4)` runs the
same conversion over `.mkv` sources, and `Konverter Enkel Pulje` works through a
release in size-bounded batches.

## Deploying

Pages only publishes when dispatched — a merge to `main` does not deploy.

```bash
gh workflow run static.yml --ref main
```

Assets in the pages reference `player-app.js?v=N` and `player.css?v=N`; bump the
number in the same commit as the change, or browsers keep the cached copy.

## Notes and limits

- **H.265**: the library is HEVC in MP4. Safari, iOS and most TVs play it;
  Chrome and Firefox on Linux generally do not. Choosing MP4-only was deliberate,
  so a page that will not play is usually the browser, not a dead file.
- **Bandwidth**: GitHub serves release assets and does not send CORS headers, so
  parallel-range "accelerated" playback cannot beat a plain stream — measured
  25.4 MB/s for one stream versus 22.9 MB/s across eight.
- **Subtitle timing**: subtitles from a different release cut drift rather than
  sit at a fixed offset. `Sync subtitles to video` measures that per episode;
  `mode: align` only rewrites timings when the fit improves.
- **Branch rule**: development happens on `testings`; see [AGENTS.md](AGENTS.md).
