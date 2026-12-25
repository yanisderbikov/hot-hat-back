-- Retries carry the same random ID. A legacy NULL claim remains single-use.
ALTER TABLE neuro_game_order ADD COLUMN capture_claim varchar(36);
