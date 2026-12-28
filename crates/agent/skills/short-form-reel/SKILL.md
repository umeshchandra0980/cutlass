title: Short-form reel
description: Peak-edit a clip into a finished vertical reel using real speech, scene cuts, audio beats, pacing, motion, color, captions, loudness mix, and visual checks.
tools: draft.query, speech.start, speech.poll, cuts.find, beats.mark, audio.normalize, catalog.search, player.look, draft.apply
keywords: reel, short, shorts, tiktok, vertical, 9:16, hook, social, viral, clip, peak, fully, best, pro

Do NOT do lazy edits:
- NEVER split a clip into equal math fractions (e.g. duration / 3).
- NEVER slap random slide/wipe transitions on arbitrary timestamps.
- NEVER delete the only remaining clip on main — always use trim/split and keep at least one clip.
- ALWAYS use the latest `revision` and the exact `main segments now` IDs printed after every `draft.apply` (never reuse stale IDs like `seg-1` after a split).

Execute this full peak-editing pipeline (inspired by OpenFilm film + sound workflows):

1. Inspect the project & picture.
   - Call `draft.query "project"` and `draft.query "track main"` (plus audio/text tracks) to read exact clip IDs, resolution, duration, and microsecond timings (`id@start+length`).
   - Call `player.look` on the main clip to check framing and exposure before changing aspect ratio or color.
2. Analyze speech, shot changes, and audio peaks BEFORE making any cut.
   - On spoken clips, run `speech.start "<start_us> <duration_us>"`, then `speech.poll "<job>"` until it returns `words=` (`"<start_us> <end_us> <word>"`). Always finish polling before editing so the job does not go stale.
   - Call `cuts.find` to locate real visual scene/shot boundaries.
   - If the clip has music or rhythmic audio, call `beats.mark` to find real peak/beat timestamps.
3. Plan a REAL edit (not 2 random splits).
   - Set canvas to 9:16 (`set_ratio` / canvas op) when turning a horizontal clip into a Reel/Short/TikTok unless the user asks to keep 16:9.
   - Open with the strongest spoken hook inside the first 2 seconds.
   - Cut long dead air, hesitations, and false starts using real timestamps from `speech.poll`, `cuts.find`, or `beats.mark` — keep clips contiguous with zero accidental gaps.
   - Prefer clean jump cuts and subtle punch-in zooms (e.g. alternating scale 1.0 and 1.12 on emphasis beats) over cheesy wipes/slides.
4. Polish visuals, title, captions, and audio.
   - Check `catalog.search` for 1 tasteful cinematic filter or color look before applying (never invent IDs).
   - Add a crisp 2–5 word hook title at 0–2s (`add_text`) if appropriate.
   - Apply word-synced captions in one `draft.apply` call (3–5 words per cue, no overlap).
     - IMPORTANT UNIT RULE: `target {start, duration}` are in MICROSECONDS (`1s = 1000000`). `words[].start_time` and `words[].end_time` are in MILLISECONDS relative to the cue start (`1s = 1000`). Always DIVIDE microsecond word timings by 1000!
     - Exact worked example (for "Stop paying" from 0.0s to 0.6s after trimming):
       `{"add_subtitles": {"track_id": "sub_1", "cues": [{"segment_id": "cue_1", "material_id": "mat_1", "target": {"start": 0, "duration": 600000}, "words": [{"start_time": 0, "end_time": 300, "text": "Stop"}, {"start_time": 300, "end_time": 600, "text": "paying"}]}]}}`
     - NEVER put `300000` in `end_time` — verify every `word.end_time <= cue.target.duration / 1000`.
     - Use a high-contrast style via `set_caption_style` (`highlight`, `pop`, `bold-box`, or `karaoke`) positioned safely low (`set_position`, `y` between `-0.65` and `-0.72`).
   - Run `audio.normalize` so dialogue sits consistently loud without clipping.
5. Verify before finishing.
   - Confirm exact op schemas with `draft.query "ops ..."` whenever unsure instead of guessing field names.
   - Re-read modified segment(s) with `draft.query "track main"` and check framing with `player.look` at start, middle, and end.
   - Summarize the exact hook, cuts, zooms, look, captions, and loudness steps applied so the user can tweak or press Undo turn.
