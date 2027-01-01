ALTER TABLE devices ADD COLUMN firmware TEXT NOT NULL DEFAULT '';
ALTER TABLE takeover_runs ADD COLUMN diagnosis TEXT NOT NULL DEFAULT '';
-- A player watching a song may still save later steps after a manual check.
ALTER TABLE takeover_runs ADD COLUMN recheck TEXT NOT NULL DEFAULT '';
