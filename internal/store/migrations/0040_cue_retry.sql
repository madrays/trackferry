-- 旧记录和旧版本写入的记录都没有冷却时间。是否重验仍由原拒绝原因决定。
ALTER TABLE cue_rejections ADD COLUMN retry_after_ms INTEGER NOT NULL DEFAULT 0;
-- 旧摘要无法反推来源，等完整同步命中后再认领。仅同一首歌恢复时可以取回原编号。
ALTER TABLE cue_rejections ADD COLUMN scope TEXT NOT NULL DEFAULT '';
ALTER TABLE cue_rejections ADD COLUMN track_id INTEGER NOT NULL DEFAULT 0;
CREATE INDEX cue_rejections_scope ON cue_rejections(scope);
CREATE INDEX cue_rejections_track ON cue_rejections(track_id);
