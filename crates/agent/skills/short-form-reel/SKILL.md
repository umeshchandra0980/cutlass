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
4. Apply captions in one draft.apply call. Group speech into crisp lines of 3 to 5 words (no overlap).
   - IMPORTANT UNIT RULE: target {start, duration} are in MICROSECONDS (1s = 1000000). words[].start_time and words[].end_time are in MILLISECONDS relative to the cue start (1s = 1000). Always DIVIDE microsecond word timings by 1000!
   - Exact worked example (for "Stop paying" from 0.0s to 0.6s after trimming):
     {"add_subtitles": {"track_id": "sub_1", "cues": [{"segment_id": "cue_1", "material_id": "mat_1", "target": {"start": 0, "duration": 600000}, "words": [{"start_time": 0, "end_time": 300, "text": "Stop"}, {"start_time": 300, "end_time": 600, "text": "paying"}]}]}}
   - NEVER put 300000 in end_time — 300000 ms is 5 minutes! Verify every word end_time <= cue target.duration / 1000.
   - Choose a high-contrast style via set_caption_style (e.g. highlight, pop, bold-box, or karaoke) and place safely low with set_position (y -0.65 to -0.72) clear of platform UI buttons.
5. Check framing and look. Keep subject centered; verify exact op JSON schemas using draft.query "ops add_subtitles set_caption_style set_position" whenever unsure rather than guessing field names.
6. Confirm cleanly. Re-read the modified segment(s) with draft.query "segment <id>" and summarize the exact cuts made so the user can tweak or press Undo turn.
