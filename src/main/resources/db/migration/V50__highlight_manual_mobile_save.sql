-- Preserve the existing test library. In new games only a desktop owner
-- opts into automatic test history. Explicit saves are independent.
ALTER TABLE hh_highlight_player ADD COLUMN auto_test_profile boolean NOT NULL DEFAULT true;
ALTER TABLE hh_highlight_player ALTER COLUMN auto_test_profile SET DEFAULT false;
