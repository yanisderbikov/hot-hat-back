-- Supplement authoritative server time with elapsed time observed from the actual user click.
ALTER TABLE neuro_game_order ADD COLUMN client_generation_elapsed_ms bigint;
ALTER TABLE neuro_game_order ADD CONSTRAINT neuro_game_order_client_elapsed_check
    CHECK (client_generation_elapsed_ms IS NULL OR client_generation_elapsed_ms BETWEEN 0 AND 86400000);
