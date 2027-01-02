import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bandEdges, measure } from '../src/stage/spectrum.ts';

test('按采样率分频，低音、高音不串带，静音没有垫底波形', () => {
  for (const rate of [44100, 48000, 96000]) {
    const edges = bandEdges(rate, 4096);
    const bars = new Float32Array(edges.length - 1);
    const peak = (hz) => {
      const bins = new Uint8Array(2048);
      if (hz) bins[Math.round(hz * 4096 / rate)] = 255;
      measure(bins, edges, bars);
      return bars.indexOf(1);
    };
    assert.ok(peak(120) < peak(1000));
    assert.ok(peak(1000) < peak(8000));
    peak(0);
    assert.equal(Math.max(...bars), 0);
  }
});
