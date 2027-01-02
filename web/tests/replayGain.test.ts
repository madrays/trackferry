import { test } from 'node:test';
import assert from 'node:assert/strict';
import { replayLevel } from '../src/replayGain.ts';

test('标签不全或不可信保持原音量，零分贝有效，不混用专辑和单曲峰值', () => {
  for (const tags of [{}, { replay_gain_db: -5 }, { replay_peak: 2 }, { replay_gain_db: 5, replay_album_peak: 1 },
    { replay_gain_db: Infinity, replay_peak: .5 }, { replay_gain_db: -5, replay_peak: -1 }]) {
    assert.equal(replayLevel(tags), 1);
  }
  assert.equal(replayLevel({ replay_gain_db: 0, replay_peak: .9, replay_album_gain_db: -10, replay_album_peak: 1 }), 1);
});
test('单曲优先，专辑回退，峰值限制和增益上限', () => {
  assert.equal(replayLevel({ replay_gain_db: 6, replay_peak: .8 }), .98 / .8);
  assert.equal(replayLevel({ replay_gain_db: 60, replay_peak: .01 }), 4);
  assert.equal(replayLevel({ replay_album_gain_db: -20, replay_album_peak: .4 }), .1);
});
