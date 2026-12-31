-- A seek can push a shorter stream. Speakers may report either duration.
ALTER TABLE speaker_sleep ADD COLUMN length_ms INTEGER NOT NULL DEFAULT 0;
ALTER TABLE speaker_sleep ADD COLUMN slice_ms INTEGER NOT NULL DEFAULT 0;

DROP TRIGGER speaker_sleep_new_run;
CREATE TRIGGER speaker_sleep_new_run AFTER INSERT ON takeover_runs
BEGIN
    UPDATE speaker_sleep SET run_id=NEW.id, audio_id='', until_ms=0, length_ms=0, slice_ms=0
        WHERE device_id=NEW.device_id AND state='active';
END;
