-- 旧记录和旧版本写入的记录都没有冷却时间。是否重验仍由原拒绝原因决定。
ALTER TABLE cue_rejections ADD COLUMN retry_after_ms INTEGER NOT NULL DEFAULT 0;
