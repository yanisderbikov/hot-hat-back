-- Consent does not create a recording. A mixed-test order requests exactly one target capture.
CREATE TABLE neuro_game_consent (
    room_id text NOT NULL,
    game_number integer NOT NULL,
    player_uid text NOT NULL,
    consent_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (room_id,game_number,player_uid)
);
ALTER TABLE neuro_game_order
    ALTER COLUMN reference_key DROP NOT NULL,
    ALTER COLUMN reference_mime DROP NOT NULL,
    DROP CONSTRAINT neuro_game_order_state_check,
    ADD CONSTRAINT neuro_game_order_state_check CHECK (state IN ('capturing','queued','starting','processing','ready','failed')),
    ADD COLUMN capture_turn_id text,
    ADD COLUMN capture_deadline_at timestamptz,
    ADD COLUMN capture_started_at timestamptz,
    ADD COLUMN capture_finished_at timestamptz,
    ADD COLUMN failure_code text,
    ADD CONSTRAINT neuro_game_order_reference_check CHECK (state IN ('capturing','failed') OR (reference_key IS NOT NULL AND reference_mime IS NOT NULL));
DROP INDEX neuro_game_one_inflight;
CREATE UNIQUE INDEX neuro_game_one_inflight ON neuro_game_order(requester_uid)
    WHERE state IN ('capturing','queued','starting','processing');
CREATE INDEX neuro_game_capture_target ON neuro_game_order(room_id,game_number,target_uid)
    WHERE state='capturing';
