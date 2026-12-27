title: Short-form reel
description: Turn a clip into a tight vertical reel with clean cuts, punch-in framing, captions, and visual check.
tools: draft.query, speech.start, speech.poll, draft.apply
keywords: reel, short, shorts, tiktok, vertical, 9:16, hook, social, viral, clip

Inspect first, keep edits reversible in minimal draft.apply calls, never overlap cues on the same lane, and verify final framing before finishing.

1. Inspect the project. Call draft.query "project", then "track <id>" for video, audio, and text lanes to read exact clip ids and microsecond timings (id@start+length).
2. Read speech before cutting. Run speech.start "<start_us> <duration_us>" on the spoken clip, then speech.poll "<job>" until it returns words= ("<start_us> <end_us> <word>"). Always finish polling before any edit so the job does not become stale.
3. Plan tight pacing.
   - Start with the strongest spoken hook inside the first 2 seconds.
   - Cut long dead air or false starts, keeping clips contiguous without unintentional gaps.
   - Never overlap two captions or two main video clips on the same lane.
4. Apply captions in one draft.apply call. Group speech into crisp lines of 3 to 5 words (no overlap). Use add_subtitles on a new text lane (or add_caption tied to source_id) with word times in MILLISECONDS relative to each cue's start. Choose a high-contrast style via set_caption_style (e.g. highlight, pop, bold-box, or karaoke) and place safely low with set_position (y -0.65 to -0.72) clear of platform UI buttons.
5. Check framing and look. Keep subject centered; verify exact op JSON schemas using draft.query "ops add_subtitles set_caption_style set_position" whenever unsure rather than guessing field names.
6. Confirm cleanly. Re-read the modified segment(s) with draft.query "segment <id>" and summarize the exact cuts made so the user can tweak or press Undo turn.
