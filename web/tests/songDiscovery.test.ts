import { test } from 'node:test';
import assert from 'node:assert/strict';
import { suggestions } from '../src/songDiscovery.ts';

test('同一录音不同来源、邻近曲目和失效项不重复推荐，保留不同歌手的同名歌', () => {
  const song = (track_id, title, artist = '甲') => ({ track_id, title, artist });
  const queue = [song(1,'甲'), song(2, '乙'), song(3,'丙')];
  const result = suggestions(queue, 1, [
    { name: '专辑', songs: [song(1,'甲'), song(4,'乙！'), song(5,'丙'), song(6,'丁')] },
    { name: '热门', songs: [song(7,'丁'), song(8,'丁', '乙'), { ...song(9,'戊'), why: '失效' }] },
  ]);
  assert.deepEqual(result.map((g) => g.songs.map((s) => s.track_id)), [[6], [8]]);
});
