import { test } from 'node:test';
import assert from 'node:assert/strict';
import { findSetting, searchSettings, settingTargets, visibleSettingGroups } from '../src/settings.ts';

const admin = { admin: true, alarms: true, mode: true, order: true, eq: true, timer: true, editAddress: true };
const all = settingTargets(visibleSettingGroups(admin));

test('设置目录保留合并页签旧键，旧称直达新组和子项', () => {
  const result = (q: string) => searchSettings(all, q).map((t) => t.id);
  for (const [name, id] of Object.entries({ 取歌地址: 'address', 下载转存: 'acquire', 运行日志: 'logs', 'Ｎｏｎ＿Ｍｕｓｉｃ': 'non-music',
    '小爱 识别': 'listen', '服务端 诊断': 'logs', '转 成': 'codec', 'ＡＡＣ': 'codec', '更新 代理': 'update-proxy', '我的设备': 'sessions' })) {
    assert.equal(result(name)[0], id, name);
  }
  assert.deepEqual(result('语音与点歌'), ['playing', 'listen', 'voice-format', 'non-music']);
  assert.deepEqual(result('外部找歌'), ['sources', 'servers']);
  assert.deepEqual(result('音质与音效'), ['quality', 'eq']);
  assert.equal(result('音箱')[0], 'speakers');
  assert.equal(result('音箱 不存在').length, 0);
  assert.equal(findSetting(all, 'speaker-link')?.id, 'xiaomi');
  assert.equal(findSetting(all, 'ops-storage')?.id, 'storage');
  assert.equal(findSetting(all, 'playing')?.group, '播放');
  assert.equal(findSetting(all, 'connection')?.group, '设备与安全');
  assert.equal(findSetting(all, 'ai-music')?.place.page, 'speakers');
});

test('权限和能力先于索引，纯听优先于管理员，隐藏项也不能用旧键定位', () => {
  const local = settingTargets(visibleSettingGroups({ ...admin, local: true, mode: false, eq: false }));
  const guest = settingTargets(visibleSettingGroups({ admin: false, alarms: false, eq: false, timer: false }));
  for (const targets of [local, guest]) {
    for (const id of ['experience', 'eq', 'alarms', 'address', 'playing', 'logs', 'speaker-link', 'update-proxy', 'order']) {
      assert.equal(findSetting(targets, id), undefined);
    }
    for (const q of ['在外地址', '闹钟授权', '语音问答', '下载转存', '会员优先', '投屏', '运行日志']) assert.deepEqual(searchSettings(targets, q), []);
    assert.deepEqual(searchSettings(targets, 'VIP').map((t) => t.id), ['members']);
  }
  for (const id of ['say', 'announce', 'codec']) assert.equal(findSetting(local, id), undefined);
  assert.equal(findSetting(guest, 'timer'), undefined);
  assert.equal(findSetting(local, 'timer')?.group, '播放');
});
