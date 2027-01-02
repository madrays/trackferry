import { test } from 'node:test';
import assert from 'node:assert/strict';
import { playlistBatch } from '../src/playlistBatch.ts';

const tracks = Array.from({length: 2001}, (_, i) => ({ track_id: i + 1 }));
const detail = (ids: number[], total = ids.length) => ({ entries: ids.map((id) => ({ track: { id } })), total });

test('跨批去重，多目标只续缺回执的那一张，回读不冒充新增', async () => {
  const writes = [], reads = [];
  const run = playlistBatch(['a', 'b'], [...tracks, tracks[0]], {
    async playlist(id) { reads.push(id); return detail([1, 2]); },
    async addTracksToPlaylists(ids, songs) {
      writes.push([ids.join(), songs.length, songs[0].track_id]);
      return { targets: [{ id: ids[0], status: 'changed', added: songs.length }] };
    },
  }, () => true);
  const first = await run();
  assert.equal(first[0].added, 2001);
  assert.equal(first[1].status, 'unconfirmed');
  const last = await run('b');
  assert.equal(last[1].unchanged, 2);
  assert.equal(last[1].added, 1999);
  assert.deepEqual(reads, ['b']);
  assert.deepEqual(writes, [['a,b', 2000, 1], ['a', 1, 2001], ['b', 1999, 3]]);
});

test('半批成功或断线时，读不全和撤权均不重写，核实后仅补缺项', async () => {
  for (const lost of [true, false]) {
    const writes = [];
    let read = 0;
    const run = playlistBatch(['r'], tracks.slice(0, 3), {
      async playlist() {
        if (++read === 1) return detail([1], 2);
        if (read === 2) return { ...detail([]), read_only: true };
        return detail([1, 3]);
      },
      async addTracksToPlaylists(ids, songs) {
        writes.push(songs.map((s) => s.track_id));
        if (lost && writes.length === 1) throw new Error('断线');
        return { targets: [{ id: 'r', status: 'changed', added: 1, failed: songs.length - 1 }] };
      },
    }, () => true);
    await run();
    for (let i = 0; i < 2; i++) assert.equal((await run('r'))[0].status, 'unconfirmed');
    const [result] = await run('r');
    assert.equal(result.added, lost ? 1 : 2);
    assert.equal(result.unchanged, lost ? 2 : 1);
    assert.deepEqual(writes, [[1,2,3], [2]]);
  }
});

test('换服后中止下一批和重试', async () => {
  let live = true, count = 0;
  const run = playlistBatch(['r'], tracks, {
    playlist: assert.fail, async addTracksToPlaylists() {
      live = false;
      count++;
      return { targets: [{ id: 'r', status: 'changed', added: 2000 }] };
    },
  }, () => live);
  await assert.rejects(run());
  await assert.rejects(run('r'));
  assert.equal(count, 1);
});

test('回读总数自洽但缺少已确认的歌曲，保留断点且不覆盖已有计数', async () => {
  let writes = 0;
  const run = playlistBatch(['a'], tracks.slice(0, 3), {
    async playlist() { return detail([1]); },
    async addTracksToPlaylists() {
      writes++;
      return { targets: [{ id: 'a', status: 'failed', added: 1, unchanged: 1, failed: 1 }] };
    },
  }, () => true);
  await run();
  const [result] = await run('a');
  assert.deepEqual([result.status, result.added, result.unchanged, writes], ['unconfirmed', 1, 1, 1]);
});
