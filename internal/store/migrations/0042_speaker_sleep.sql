-- No stream URLs or login credentials. A plan belongs to one physical binding.
CREATE TABLE speaker_sleep (
    device_id TEXT PRIMARY KEY REFERENCES devices(device_id) ON DELETE CASCADE,
    revision TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('active','stopping','failed')),
    deadline_ms INTEGER NOT NULL,
    message TEXT NOT NULL DEFAULT '',
    owner INTEGER,
    linked_ms INTEGER NOT NULL,
    run_id INTEGER NOT NULL DEFAULT 0,
    audio_id TEXT NOT NULL DEFAULT '',
    until_ms INTEGER NOT NULL DEFAULT 0
);

-- Losing access even temporarily must not revive the old plan on rejoin.
CREATE TRIGGER speaker_sleep_detach AFTER UPDATE OF in_account, mode, account, hardware, miot_did ON devices
WHEN NEW.in_account = 0 OR NEW.mode <> 'takeover' OR NEW.account <> OLD.account
    OR NEW.hardware <> OLD.hardware OR NEW.miot_did <> OLD.miot_did
BEGIN
    DELETE FROM speaker_sleep WHERE device_id = OLD.device_id;
END;

CREATE TRIGGER speaker_sleep_revoke AFTER UPDATE OF disabled, experience_policy ON users
WHEN NEW.disabled <> 0 OR NEW.experience_policy <> 'switchable'
BEGIN
    UPDATE speaker_sleep SET state='failed', message='家庭控制权限已收回', revision=hex(randomblob(16))
        WHERE owner=OLD.id AND state <> 'failed';
END;
CREATE TRIGGER speaker_sleep_remove AFTER DELETE ON users
BEGIN
    UPDATE speaker_sleep SET state='failed', message='家庭控制权限已收回', revision=hex(randomblob(16)), owner=NULL
        WHERE owner=OLD.id;
END;

-- A new run (including an alarm or test) invalidates earlier playback evidence
-- in the same transaction, even if the process dies before the first push.
CREATE TRIGGER speaker_sleep_new_run AFTER INSERT ON takeover_runs
BEGIN
    UPDATE speaker_sleep SET run_id=NEW.id, audio_id='', until_ms=0
        WHERE device_id=NEW.device_id AND state='active';
END;
