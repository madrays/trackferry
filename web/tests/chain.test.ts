import assert from 'node:assert/strict';
import test from 'node:test';
import { gather } from '../src/chain.ts';
import type { Story } from '../src/story.ts';

const story = (key: string, deviceId: string, auto = false, kind: Story['kind'] = auto ? 'push' : 'command') => ({ key, deviceId, auto, kind, run: null }) as Story;

test('三台音箱各连播一百首，口令仍在，连播各收成一条', () => {
  const songs = Array.from({ length: 300 }, (_, i) => story(`r${300 - i}`, `d${i % 3}`, true));
  const rows = gather([...songs, story('c1', 'd0')]);
  assert.deepEqual(rows.map((r) => [r.chain, r.songs.length]), [[true, 100], [true, 100], [true, 100], [false, 1]]);
});

test('中间插一句口令，前后是两段，别的音箱不受影响', () => {
  const rows = gather([story('r6', 'd1', true), story('c5', 'd1'), story('r4', 'd2', true), story('r3', 'd1', true), story('r2', 'd2', true), story('c1', 'd1')]);
  assert.deepEqual(rows.map((r) => [r.key, r.songs.map((s) => s.key).join()]), [['+c5', 'r6'], ['c5', 'c5'], ['+d2', 'r4,r2'], ['+c1', 'r3'], ['c1', 'c1']]);
});

test('没有标记的旧记录照样一首一条，试一句不打断连播', () => {
  assert.equal(gather([story('r2', 'd1', false, 'push'), story('r1', 'd1', false, 'push')]).length, 2);
  assert.equal(gather([story('r2', 'd1', true), { ...story('f1', '', false, 'try'), deviceId: undefined }, story('r1', 'd1', true)]).length, 2);
});
