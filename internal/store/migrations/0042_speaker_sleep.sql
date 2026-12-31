-- No stream URLs or login credentials. A plan belongs to one physical binding.
CREATE TABLE speaker_sleep (
    device_id TEXT PRIMARY KEY REFERENCES devices(device_id) ON DELETE CASCADE,
    revision TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('active','stopping','failed')),
    deadline_ms INTEGER NOT NULL,
    message TEXT NOT NULL DEFAULT '',
    owner INTEGER,
    linked_ms INTEGER NOT NULL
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
