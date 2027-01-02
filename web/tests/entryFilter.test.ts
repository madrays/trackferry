import { test } from 'node:test';
import assert from 'node:assert/strict';
import { matchesEntry, playCount, entryCollection } from '../src/entryFilter.ts';

test('缺歌包括不可播，播放时只取可播在线歌，库内按编号去重', () => {
  const rows = [{ state: 'library', track: {id: 1} }, { state: 'library', track: {id: 1} },
    { state: 'online', key: 'a' }, { state: 'missing', key: 'b', why: '会员' }, { state: 'missing' }, { state: 'online' }];
  assert.deepEqual(rows.filter((e) => matchesEntry(e, 'missing')), rows.slice(2));
  assert.deepEqual(rows.filter((e) => matchesEntry(e, 'playable')), rows.slice(0, 3));
  assert.equal(playCount(rows, 'missing'), 1);
  assert.equal(playCount(rows, 'playable'), 2);
  assert.equal(playCount(rows, 'library'), 1);
  assert.equal(entryCollection('x', 'missing').only, 'online');
  assert.equal(entryCollection('x', 'playable').only, undefined);
});
