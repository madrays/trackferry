import assert from 'node:assert/strict';
import { test } from 'node:test';
import { fadeSeconds, overlap } from '../src/crossfade.ts';

test('切歌淡化默认关，按半秒调整且不超过下一首的一半', () => {
  assert.equal(fadeSeconds(Number(undefined)), 0);
  assert.equal(fadeSeconds(-1), 0);
  assert.equal(fadeSeconds(2.4), 2.5);
  assert.equal(fadeSeconds(20), 8);
  assert.equal(overlap(0, .5, 30), false);
  assert.equal(overlap(2, 1.5, 2), false);
  assert.equal(overlap(2, 1, 2), true);
  assert.equal(overlap(2, 0, 300), false);
  assert.equal(overlap(2, 1, Infinity), false);
});
