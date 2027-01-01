import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  orderedSelectedIds,
  pruneSelection,
  selectionFilled,
  playlistReplies,
  playlistResults,
  toggleAllSelection,
  toggleSelection,
} from '../src/batchSelection.ts';

test('单选、全选与反选保持稳定集合语义', () => {
  let sel = new Set<number>();
  sel = toggleSelection(sel, 10);
  sel = toggleSelection(sel, 20);
  assert.deepEqual([...sel], [10, 20]);
  sel = toggleSelection(sel, 10);
  assert.deepEqual([...sel], [20]);

  sel = toggleAllSelection(sel, [10, 20, 30]);
  assert.deepEqual([...sel].sort((a, b) => a - b), [10, 20, 30]);

  // 全部选中后再点全选会清空当前范围
  sel = toggleAllSelection(sel, [10, 20, 30]);
  assert.equal(sel.size, 0);
});

test('全选按上限截断，到上限后再点就清空', () => {
  const ids = [1, 2, 3, 4, 5];
  let sel = toggleAllSelection(new Set([4]), ids, 3);
  assert.deepEqual([...sel].sort((a, b) => a - b), [1, 2, 4]);
  assert.equal(selectionFilled(sel, ids, 3), true);
  sel = toggleAllSelection(sel, ids, 3);
  assert.equal(sel.size, 0);
  assert.equal(selectionFilled(sel, ids, 3), false);
  assert.equal(selectionFilled(new Set(), [], 3), false);
});

test('筛选后自动剔除不在列表中的曲目并按展示顺序导出', () => {
  const picked = new Set([3, 1, 99]);
  const pruned = pruneSelection(picked, [2, 3, 1]);
  assert.deepEqual([...pruned].sort((a, b) => a - b), [1, 3]);

  const ordered = orderedSelectedIds([{ id: 2 }, { id: 3 }, { id: 1 }, { id: 3 }], pruned);
  assert.deepEqual(ordered, [3, 1]);
});

const cases = JSON.parse(readFileSync(new URL('../../native-core/testdata/policy_cases.json', import.meta.url), 'utf8'));
for (const v of cases) {
  if (!v.playlist_actions) continue;
  test(`逐张歌单的可用操作 · ${v.name}`, () => {
    const replies = playlistReplies(v.request.expected, v.request.targets);
    assert.deepEqual(replies.flatMap((t) => playlistResults(t, false).map((r) => r.action)), v.playlist_actions);
  });
}

test('计数来自回执，只有单曲能从状态确定首数', () => {
  const target = { id: 'a', name: '本地', status: 'changed' } as const;
  const first = (added: number, unchanged: number) => playlistResults({ ...target, added, unchanged }, false)[0];
  assert.deepEqual(first(3, 2).title.match(/\d+/g), ['3', '2']);
  assert.deepEqual(first(5, 0).title.match(/\d+/g), ['5']);
  assert.deepEqual(playlistResults({ ...target, status: 'unchanged', unchanged: 4 }, false)[0].title.match(/\d+/g), ['4']);
  assert.doesNotMatch(playlistResults(target, false)[0].title, /\d/);
  assert.match(playlistResults(target, true)[0].title, /1/);
  const queued = { ...target, status: 'queued' } as const;
  assert.equal(playlistResults(queued, true)[0].detail, '');
  assert.match(playlistResults(queued, true, true)[0].detail, /入库后自动加入/);
});

test('重试只替换指定歌单，漏回、重复或错号均不报成功', () => {
  const t = { id: 'a', name: '本地', status: 'changed' } as const;
  const old = playlistReplies(['a', 'b', 'c'], [{ ...t, id: 'b', status: 'queued' }, t]);
  assert.deepEqual(old.map((r) => r.status), ['changed', 'queued', 'unconfirmed']);
  const retry = { ...t, id: 'c', status: 'unchanged' } as const;
  for (const bad of [[t], [retry, retry], []]) {
    assert.deepEqual(playlistReplies(['c'], bad, old), old);
  }
  assert.deepEqual(playlistReplies(['c'], [retry], old), [t, old[1], retry]);
});
