-- 播放会话：每台设备自己的播放列表，只有创建它的登录能看到。
-- 位置单独一小行，换歌只写它；整份清单在另一张表，只在变化时写。
-- device 是「web:网页会话令牌的哈希」或「app:原生端设备号」。
CREATE TABLE play_sessions (
    id          TEXT PRIMARY KEY,
    user_id     INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    device      TEXT NOT NULL,
    create_key  TEXT NOT NULL,
    slot        INTEGER NOT NULL,
    round       INTEGER NOT NULL,
    position_ms INTEGER NOT NULL,
    seq         INTEGER NOT NULL,
    used_ms     INTEGER NOT NULL,
    path        TEXT NOT NULL, -- 当前这首的曲库路径，换了编号时靠它找回
    UNIQUE (user_id, device, create_key)
);
CREATE INDEX idx_play_sessions_used ON play_sessions(used_ms);

-- list 是 internal/playlist 的存取格式；origin 是列表从哪来（JSON）；done 是最近做过的操作的键，重发时不再做一遍。
CREATE TABLE play_session_lists (
    id   TEXT PRIMARY KEY REFERENCES play_sessions(id) ON DELETE CASCADE,
    list BLOB NOT NULL,
    origin TEXT NOT NULL,
    done TEXT NOT NULL
);

-- 登录没了，列表立即跟着删。退出、踢下线、改密码、停用、过期清理都会走到这里，不用每处记得。
CREATE TRIGGER play_sessions_web_out AFTER DELETE ON sessions BEGIN
    DELETE FROM play_sessions WHERE user_id = OLD.user_id AND device = 'web:' || hex(OLD.token_hash);
END;
CREATE TRIGGER play_sessions_app_out AFTER DELETE ON client_devices BEGIN
    DELETE FROM play_sessions WHERE user_id = OLD.user_id AND device = 'app:' || OLD.id;
END;
CREATE TRIGGER play_sessions_app_revoked AFTER UPDATE OF revoked_at ON client_devices WHEN NEW.revoked_at <> '' BEGIN
    DELETE FROM play_sessions WHERE user_id = OLD.user_id AND device = 'app:' || OLD.id;
END;
