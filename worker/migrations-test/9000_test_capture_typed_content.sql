-- Test-only columns for the two fields production deliberately keeps nowhere
-- (#184, decision 0015).
--
-- The test environment uses its own D1 and its own migration tree: copies of
-- every production migration plus this one. Production's schema still has no
-- column that could hold either the address or the description as typed, so
-- production cannot keep them even if a switch is flipped by mistake.
--
-- Both are nullable so rows written before a capture run (or with the
-- committed-off switch left off) read back as NULL rather than failing.
--
--   description_typed — what the reporter actually typed, before the relay
--                       composed the crew's address block onto it.
--   reporter_address  — the address the request carried, kept as sent. The
--                       city is sent the trimmed address through the request
--                       path; this copy is for diagnosis only and is never
--                       read by the promote path or logged.
ALTER TABLE reports ADD COLUMN description_typed TEXT;
ALTER TABLE reports ADD COLUMN reporter_address TEXT;
