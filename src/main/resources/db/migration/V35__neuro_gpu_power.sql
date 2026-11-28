-- SCRUM-65: shared state of the Immers RTX 4090 power controller.
-- Kept in Postgres so a backend restart or a second Railway replica neither
-- forgets the idle timer nor repeats an Unshelve/Shelve request.
CREATE TABLE IF NOT EXISTS neuro_gpu_power (
    name varchar(64) PRIMARY KEY,
    last_demand_at timestamptz NOT NULL DEFAULT now(),
    wake_requested_at timestamptz,
    last_action varchar(20),
    last_action_at timestamptz,
    last_status varchar(40),
    checked_at timestamptz,
    last_error text
);
