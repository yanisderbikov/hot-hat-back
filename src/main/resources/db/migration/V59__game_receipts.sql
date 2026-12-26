ALTER TABLE neuro_replacement_job ADD COLUMN IF NOT EXISTS wan_receipt_hash varchar(64);
ALTER TABLE neuro_replacement_job ADD COLUMN IF NOT EXISTS wan_receipt_id varchar(25);
CREATE UNIQUE INDEX IF NOT EXISTS neuro_wan_receipt ON neuro_replacement_job(wan_receipt_hash)
    WHERE wan_receipt_hash IS NOT NULL;
ALTER TABLE neuro_game_order ADD COLUMN IF NOT EXISTS charge_returned boolean NOT NULL DEFAULT false;
