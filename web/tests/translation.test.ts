import { test } from 'node:test';
import assert from 'node:assert/strict';
import { parseLRC, translationRows, progressOf } from '../src/lyrics.ts';

test('识别成组的双语行，保留时间轴、合唱、折行和第二声部', () => {
  const lines = parseLRC([
    '[00:01]<00:01>Test <00:02>one', '[00:01]测试一',
    '[00:03]Example two', '[00:03]示例二',
    '[00:05]中文', '[00:05]折行',
    '[00:06]A: Test', '[00:06]乙：测试',
    '[00:07]Test', '[00:07]<00:07>另一声部',
    '[00:08]Test', '[00:08]示例三', '[00:08]合唱',
    '[00:09]日本語です', '[00:09]日文示例',
  ].join('\n'));
  const before = progressOf(lines, 0, 1800);
  assert.deepEqual([...translationRows(lines)], [0,1]);
  assert.equal(progressOf(lines, 0, 1800), before);
  assert.equal(lines[0].text, 'Test one\n测试一');
  assert.equal(translationRows(lines.slice(0, 1)).size, 0);
});
