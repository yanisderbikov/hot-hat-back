-- Distinguish test-only unlimited requests from ordinary match ammo/budget.
-- Record queue start and terminal checkpoint independently from playback.
ALTER TABLE neuro_game_order ADD COLUMN test_order boolean NOT NULL DEFAULT false;
ALTER TABLE neuro_game_order ADD COLUMN generation_started_at timestamptz;
ALTER TABLE neuro_game_order ADD COLUMN generation_finished_at timestamptz;
UPDATE neuro_game_order SET generation_finished_at=updated_at WHERE state IN ('ready','failed');
