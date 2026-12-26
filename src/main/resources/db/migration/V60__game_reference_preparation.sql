-- Existing on-demand consents do not authorize recording in the lobby.
ALTER TABLE neuro_game_consent
    ADD COLUMN prepare_at timestamptz,
    ADD COLUMN prepare_claim text,
    ADD COLUMN prepare_until timestamptz;
CREATE INDEX neuro_game_target_history ON neuro_game_order(target_uid,created_at DESC) WHERE state='ready';
CREATE INDEX neuro_game_ready_history ON neuro_game_order(created_at DESC,id DESC) WHERE state='ready';
CREATE INDEX neuro_game_reference_users ON neuro_game_order(reference_key) WHERE reference_key IS NOT NULL;
