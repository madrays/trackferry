import { test } from 'node:test';
import assert from 'node:assert/strict';
import { appendOnlineSongPage, canPrepareAlarmOnlineSong, currentSearchMembers, onlineSongCategoryEnabled, readSearchMembers, searchMembersKey, visibleOnlineSongs } from '../src/search-results.ts';
import type { OnlineSong } from '../src/api.ts';

const song = (key: string, fields: Partial<OnlineSong> = {}) => ({
  key, source: 'kuwo', title: key, artist: '', duration_ms: 0, restricted: false, ...fields,
}) as OnlineSong;

test('会员筛选只隐藏明确标记的线上歌曲，dead、说明和缺省元数据照常保留', () => {
  const rows = [
    song('member', { restricted: true }),
    song('dead', { dead: '已下架' }),
    song('preview', { note: '试听' }),
    song('unknown', { restricted: undefined as unknown as boolean, dead: undefined, note: undefined }),
  ];
  assert.deepEqual(visibleOnlineSongs(rows, false).map((row) => row.key), ['dead', 'preview', 'unknown']);
  assert.deepEqual(visibleOnlineSongs(rows, true), rows);
  assert.deepEqual(visibleOnlineSongs([rows[0]], false), []);
  assert.deepEqual(visibleOnlineSongs([rows[0]], true).map((row) => row.key), ['member']);
  const hiddenPage = { songs: [rows[0]], page: 1, more: true };
  assert.equal(visibleOnlineSongs(hiddenPage.songs, false).length, 0);
  assert.equal(hiddenPage.more, true);
});

test('偏好按普通网页和本机应用作用域分开，默认关闭', () => {
  const accountA = searchMembersKey('server-a', 1);
  const accountB = searchMembersKey('server-a', 2);
  const otherServer = searchMembersKey('server-b', 1);
  const localApp = searchMembersKey('server-a', 1, 'server-a:1');
  assert.equal(accountA, 'trackferry.search.show-members.server-a:1');
  assert.notEqual(accountA, accountB);
  assert.notEqual(accountA, otherServer);
  assert.notEqual(accountA, localApp);
  assert.equal(readSearchMembers(accountA, { getItem: () => null }), false);
  assert.equal(readSearchMembers(accountA, { getItem: () => '1' }), true);
  assert.equal(readSearchMembers(accountA, { getItem: () => { throw new Error('storage unavailable'); } }), false);
  assert.equal(currentSearchMembers({ key: accountA, value: true }, accountA, { getItem: () => '0' }), true);
  assert.equal(currentSearchMembers({ key: accountA, value: true }, accountB, { getItem: () => '0' }), false);
});

test('全部会员的首屏仍能进入歌曲并翻到后续普通结果', () => {
  const first = [song('member-a', { restricted: true }), song('member-b', { restricted: true })];
  const visibleFirst = visibleOnlineSongs(first, false);
  assert.equal(visibleFirst.length, 0);
  assert.equal(onlineSongCategoryEnabled(visibleFirst.length, true), true);
  const second = [song('ordinary-c')];
  const all = appendOnlineSongPage({ songs: first, page: 1, more: true }, { songs: second, page: 2, more: false }, 2);
  assert.deepEqual(visibleOnlineSongs(all.songs, false).map((row) => row.key), ['ordinary-c']);
  assert.equal(onlineSongCategoryEnabled(1, false), true);
  assert.equal(onlineSongCategoryEnabled(0, false), false);
});

test('闹钟在线结果先筛会员再取十首，单曲准备拒绝会员和失效歌曲', () => {
  const rows = [
    ...Array.from({ length: 12 }, (_, i) => song('member-' + i, { restricted: true })),
    song('ordinary-1'), song('ordinary-2'), song('dead', { dead: '已失效' }),
  ];
  assert.equal(visibleOnlineSongs(rows, false).slice(0, 10).length, 3);
  assert.equal(visibleOnlineSongs(rows, true).slice(0, 10).length, 10);
  assert.equal(canPrepareAlarmOnlineSong(rows[0]), false);
  assert.equal(canPrepareAlarmOnlineSong(rows[rows.length - 1]), false);
  assert.equal(canPrepareAlarmOnlineSong(rows[12]), true);
});

test('翻页保留平台返回顺序、去重并按原始 more 继续', () => {
  const first = { songs: [song('a'), song('b')], page: 1, more: true };
  const second = { songs: [song('b', { restricted: true }), song('c')], page: 2, more: true };
  const third = appendOnlineSongPage(first, second, 2);
  assert.deepEqual(third.songs.map((row) => row.key), ['a', 'b', 'c']);
  assert.equal(third.page, 2);
  assert.equal(third.more, true);
  const hiddenPage = appendOnlineSongPage(third, { songs: [song('c'), song('d', { restricted: true })], more: true }, 3);
  assert.deepEqual(hiddenPage.songs.map((row) => row.key), ['a', 'b', 'c', 'd']);
  assert.equal(hiddenPage.page, 3);
  assert.equal(hiddenPage.more, true);
  assert.deepEqual(visibleOnlineSongs(hiddenPage.songs, false).map((row) => row.key), ['a', 'b', 'c']);
  assert.equal(appendOnlineSongPage(hiddenPage, { songs: [], more: false }, 4).more, false);
});
