# Subtitle inbox

Drop subtitle files here and the **Import subtitles from the inbox** workflow turns
them into the site's subtitles automatically.

- Files may be `.srt`, `.ass`, `.ssa` or `.vtt`, or a `.zip` holding any of them.
- Each file is matched to its episode by the `S01E04` in its name, so name them
  `Lucifer.S01E02.srt`, `Demon Slayer - S02E05.ass` and so on.
- The workflow converts each one to WebVTT, writes it into the show's
  `S##/Subs/` folder, points that episode page at it, and then clears this
  folder. Nothing else needs doing.
- A file it cannot match is named in the run summary and left out, so a typo in
  the episode number shows up instead of silently vanishing.
- Upload straight from GitHub by opening this folder and using **Add file → Upload
  files**, or push the files from a checkout.
