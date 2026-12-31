DROP TRIGGER speaker_sleep_new_run;
ALTER TABLE speaker_sleep DROP COLUMN run_id;
ALTER TABLE speaker_sleep DROP COLUMN audio_id;
ALTER TABLE speaker_sleep DROP COLUMN until_ms;
