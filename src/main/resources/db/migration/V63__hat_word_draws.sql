-- These are suggestions only. The saved words and their counters are unchanged.
ALTER TABLE room_word_submission
    ADD COLUMN generated_draft jsonb NOT NULL DEFAULT '[]'::jsonb;

-- One bounded row per test host, including when the old test room is deleted.
CREATE TABLE hat_test_draw (
    host_uid varchar(160) PRIMARY KEY,
    recent_keys text NOT NULL DEFAULT ''
);
