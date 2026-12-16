ALTER TABLE neuro_game_order ADD COLUMN scenario text;
ALTER TABLE neuro_game_order DROP CONSTRAINT neuro_game_order_preset_check;
ALTER TABLE neuro_game_order ADD CONSTRAINT neuro_game_order_preset_check
    CHECK (preset IN ('frutini','ketchup','syrup','boiling','custom'));
ALTER TABLE neuro_game_order ADD CONSTRAINT neuro_game_order_scenario_check
    CHECK ((preset='custom' AND scenario IS NOT NULL AND char_length(scenario) BETWEEN 1 AND 296)
        OR (preset<>'custom' AND scenario IS NULL));
