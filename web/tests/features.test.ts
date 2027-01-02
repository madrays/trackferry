import { test } from 'node:test';
import assert from 'node:assert/strict';
import { findSetting, searchSettings, settingTargets, visibleSettingGroups } from '../src/settings.ts';
import { features, webEntry } from './features.ts';

test('功能目录覆盖设置、播放页、歌曲菜单、队列和服务器场景', () => {
  const cases = {
    homeAdmin: ['acquire', 'alarms', 'announce', 'folders-view', 'server.cache'],
    withMv: ['player.mv'], onlineReady: ['song.acquire'], localEligible: ['song.download', 'queue.download'],
  };
  assert.deepEqual(features.map(f => f.id).sort(), Object.values(cases).flat().sort(), 'web 漏测入口');
  for (const [scene, ids] of Object.entries(cases)) {
    assert.deepEqual(features.filter(f => f.when === scene).map(f => f.id).sort(), ids.sort(), scene);
  }
});

for (const [scene, admin, alarms, local] of [
  ['homeAdmin', true, true, false], ['member', false, false, false],
  ['alarmMember', false, true, false], ['localPlayer', true, true, true],
] as const) {
  test(`web 设置入口、搜索和跳转 · ${scene}`, () => {
    const targets = settingTargets(visibleSettingGroups({ admin, alarms, local, eq: true, timer: true, order: true }));
    for (const f of features.filter(f => f.surface === 'settings' || f.id === 'server.cache')) {
      const id = f.id === 'server.cache' ? 'servers' : f.id;
      const hits = targets.filter(t => t.id === id);
      const label = `web ${scene} ${id}`;
      if (scene === 'homeAdmin') webEntry(f.id, hits.length);
      else assert.equal(hits.length, Number(!local && (id === 'announce' || id === 'alarms' && alarms)), label);
      const target = findSetting(targets, id);
      assert.equal(target, hits[0], label);
      if (target) {
        assert.equal(target.row, id, label);
        assert.deepEqual(target.place, { page: id === 'alarms' ? 'speakers' : 'account', id }, label);
        assert.equal(searchSettings(targets, target.title)[0], target, label);
      } else assert.ok(!searchSettings(targets, id).some(t => t.id === id), label);
    }
  });
}
