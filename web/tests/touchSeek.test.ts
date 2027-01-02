import { test } from 'node:test';
import assert from 'node:assert/strict';
import { touchSeek } from '../src/media-clock.ts';

test('按下不跳，竖向不改时间，返回轨道恢复原速，越界后仍能回拖', () => {
  const drag = touchSeek(5000, 40, 100, 200, 20000);
  assert.equal(drag(100, 40), 5000);
  assert.equal(drag(130, 40), 8000);
  assert.equal(drag(130, 136), 8000);
  assert.equal(drag(170, 136), 8250);
  assert.equal(drag(170, 40), 8250);
  assert.equal(drag(310, 40), 20000);
  assert.equal(drag(300, 40, true), 19000);
});
test('触摸轻点松手才交给原先的落点定位', () => {
  const drag = touchSeek(7000, 40, 100, 200, 20000);
  assert.equal(drag(101, 41), 7000);
  assert.equal(drag(101, 41, true), null);
});
