import { test } from 'node:test';
import assert from 'node:assert/strict';
import { homeReady, resolveSessionCapabilities, shouldShowUsernameField } from '../src/permissions.ts';
import { visibleSettingGroups, settingTargets } from '../src/settings.ts';
import type { Session } from '../src/api.ts';

test('登录页用户名框仅在 multi_user 为真时显示', () => {
  assert.equal(shouldShowUsernameField(null), false);
  assert.equal(shouldShowUsernameField({ multi_user: false }), false);
  assert.equal(shouldShowUsernameField({ multi_user: true }), true);
});

test('设置页按角色显示分组：管理员完整、无闹钟成员精简、有闹钟授权成员含闹钟', () => {
  const directory = (admin: boolean, alarms: boolean) => visibleSettingGroups({ admin, alarms, mode: true, timer: false, eq: true, order: true });
  const keys = (admin: boolean, alarms: boolean) => settingTargets(directory(admin, alarms)).filter((t) => t.id === t.entry).map((t) => t.id);
  assert.deepEqual(directory(true, true).map((g) => g.title), ['曲库', '播放', '小爱音箱', '找歌', '设备与安全', '']);
  assert.deepEqual(keys(true, true), [
    'library-sources', 'feiniu', 'navidrome', 'jellyfin', 'emby', 'folder', 'sync', 'order', 'lists', 'folders-view', 'mv',
    'experience', 'quality', 'eq', 'preload', 'playing', 'lyrics',
    'xiaomi', 'address', 'speakers', 'stereo', 'alarms', 'listen', 'voice-format', 'non-music', 'ai', 'say', 'flow', 'announce',
    'sources', 'members', 'servers', 'acquire', 'comments',
    'connection', 'me', 'appearance', 'password', 'family', 'brand', 'tv', 'home', 'hooks', 'push', 'storage', 'logs', 'backup', 'about',
  ]);
  const playback = ['experience', 'quality', 'eq', 'preload', 'lyrics'];
  const common = ['say', 'announce', 'members', 'connection', 'me', 'appearance', 'password', 'about'];
  assert.deepEqual(keys(false, false), [...playback, ...common]);
  assert.deepEqual(keys(false, true), [...playback, 'alarms', ...common]);
  assert.equal(directory(false, true).find((g) => g.items.some((t) => t.id === 'alarms'))?.title, '小爱音箱');
  for (const alarms of [true, false]) {
    const ids = settingTargets(directory(false, alarms)).map((t) => t.id);
    for (const id of ['family', 'logs', 'brand', 'playing', 'update-proxy', 'sources', 'ai', 'address', 'cast-format']) assert.ok(!ids.includes(id));
  }
});

test('会话权限解析：管理员全部放行，成员仅能管被授权音箱闹钟', () => {
  const adminSess: Session = {
    setup_required: false,
    authenticated: true,
    multi_user: true,
    user: { id: 1, username: 'admin', name: '管理员', role: 'admin' },
    can: { settings: true, alarm_devices: '*', manage_lists: 'all' },
    build: { version: 'test', commit: 'abc' },
  };
  const adminInfo = resolveSessionCapabilities(adminSess);
  assert.equal(adminInfo.isAdmin, true);
  assert.equal(adminInfo.canSettings, true);
  assert.equal(adminInfo.canManageSpeakerAlarm('any-speaker'), true);

  const memberSess: Session = {
    setup_required: false,
    authenticated: true,
    multi_user: true,
    user: { id: 2, username: 'mama', name: '妈妈', role: 'member' },
    can: { settings: false, alarm_devices: ['spk-bedroom'], manage_lists: 'some' },
    build: { version: 'test', commit: 'abc' },
  };
  const memberInfo = resolveSessionCapabilities(memberSess);
  assert.equal(memberInfo.isAdmin, false);
  assert.equal(memberInfo.canSettings, false);
  assert.equal(memberInfo.canManageAnyAlarm, true);
  assert.equal(memberInfo.canManageSpeakerAlarm('spk-bedroom'), true);
  assert.equal(memberInfo.canManageSpeakerAlarm('spk-living'), false);
});

test('「此刻」：家人账号拿不到听歌状态也能显示，管理员要等状态和记录都到', () => {
  const base = { listen: false, tv: false, playingHere: false, observer: false, commands: false };
  assert.equal(homeReady({ ...base, canSettings: false, commands: true }), true);
  assert.equal(homeReady({ ...base, canSettings: false }), false);
  assert.equal(homeReady({ ...base, canSettings: true, commands: true }), false);
  assert.equal(homeReady({ ...base, canSettings: true, commands: true, observer: true }), true);
  assert.equal(homeReady({ ...base, canSettings: true, playingHere: true }), true);
  assert.equal(homeReady({ ...base, canSettings: true, listen: true }), true);
  assert.equal(homeReady({ ...base, canSettings: false, tv: true }), true);
});
