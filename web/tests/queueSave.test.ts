import { test } from 'node:test';
import assert from 'node:assert/strict';
import { partName, queueParts, queueWriter } from '../src/queueSave.ts';

test('按先后去重并跳过失效项，整两千不拆，第两千零一首另建', () => {
  const tracks = Array.from({length: 2000}, (_, i) => ({ track_id: 2000 - i }));
  assert.equal(queueParts(tracks).parts.length, 1);
  const { parts, count, skipped } = queueParts([...tracks, {}, tracks[0], { track_id: 2001, why: '失效' }, { online: 'demo:1' }]);
  assert.equal(count, 2001);
  assert.equal(skipped, 3);
  assert.equal(parts[0][0].track_id, 2000);
  assert.equal(parts[1][0].key, 'demo:1');
  assert.equal([...partName('鱼'.repeat(40), 0, 11)].length, 40);
  assert.notEqual(partName('鱼'.repeat(40), 0, 11), partName('鱼'.repeat(40), 1, 11));
});

test('第二张断线后续存，先回读，不重建也不重发已有曲目', async () => {
  const made = [], progress = [], writes = [];
  const run = queueWriter({
    async createList(name) { made.push(name); return { guid: 'local:' + made.length }; },
    async playlist(id) { assert.equal(id, 'local:2'); return { entries: [{ track: { id: 2 } }], total: 1 }; },
    async addTracksToPlaylists([id], songs) {
      writes.push(songs.map((s) => s.track_id));
      if (writes.length === 2) throw new Error('断开');
      return { targets: [{ id, status: 'changed', added: songs.length }] };
    },
  }, () => true, [[{track_id: 1}], [{track_id: 2}, {track_id: 3}]], '通勤');
  await assert.rejects(run((n) => progress.push(n)));
  await run((n) => progress.push(n));
  assert.deepEqual(made, ['通勤 1', '通勤 2']);
  assert.deepEqual(writes, [[1], [2,3], [3]]);
  assert.deepEqual(progress, [1,2]);
});

test('创建回执丢失时先核实同名空歌单，未确认不能写', async () => {
  let attempts = 0, allowed = false, written = 0;
  const run = queueWriter({
    async createList() { attempts++; throw new Error('断线'); },
    async playlists() { return { playlists: [{ name: '通勤', guid: 'local:2', trackCount: 0 }] }; },
    async addTracksToPlaylists([id]) { written++; return { targets: [{ id, status: 'changed', added: 1 }] }; },
  }, () => true, [[{ track_id: 1 }]], '通勤', () => allowed);
  await assert.rejects(run(assert.fail));
  await assert.rejects(run(assert.fail));
  assert.equal(written, 0);
  allowed = true;
  await run(() => {});
  assert.deepEqual([attempts, written], [1,1]);
});
