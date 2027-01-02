import { useEffect, useRef } from 'react';
import { here, useHere } from '../here';
import { bandEdges, measure } from '../stage/spectrum';

export function WaveSwitch() {
  const h = useHere();
  if (!h.canEQ || typeof AudioContext === 'undefined') return null;
  return <label className="fx-option">实时音波<span className="switch"><input type="checkbox" role="switch" checked={!!h.wave}
    onChange={(e) => here.wave(e.target.checked)} /><span /></span></label>;
}

export function Spectrum() {
  const canvas = useRef<HTMLCanvasElement>(null);
  const h = useHere();
  const playing = h.on && !h.waiting && h.seeking === null;
  const key = h.songs[h.i]?.key;
  useEffect(() => {
    const c = canvas.current!, ctx = c.getContext('2d');
    if (!ctx || !playing) return;
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    let frame = 0, detach: (() => void) | undefined;
    const stop = () => {
      cancelAnimationFrame(frame);
      detach?.();
      detach = undefined;
      ctx.clearRect(0, 0, c.width, c.height);
    };
    const start = () => {
      stop();
      if (document.hidden) return;
      const tap = here.analyse();
      if (!tap) return;
      const node = tap.node, bins = new Uint8Array(node.frequencyBinCount);
      detach = tap.detach;
      const edges = bandEdges(node.context.sampleRate, node.fftSize);
      const bars = new Float32Array(edges.length - 1);
      let last = -Infinity;
      const draw = (time: number) => {
        if (document.hidden) return stop();
        frame = requestAnimationFrame(draw);
        if (time - last < (reduced.matches ? 180 : 32)) return;
        last = time;
        ctx.clearRect(0, 0, c.width, c.height);
        if (!tap.live()) return;
        node.getByteFrequencyData(bins);
        measure(bins, edges, bars);
        ctx.fillStyle = '#fff';
        const w = c.width / bars.length;
        ctx.beginPath();
        bars.forEach((level, i) => {
          const height = Math.round(level ** 2 * c.height);
          if (height) ctx.roundRect(w * (i + .18), c.height - height, w * .64, height, 6);
        });
        ctx.fill();
      };
      frame = requestAnimationFrame(draw);
    };
    start();
    document.addEventListener('visibilitychange', start);
    return () => { document.removeEventListener('visibilitychange', start); stop(); };
  }, [playing, key]);
  return <canvas ref={canvas} className="stage-wave" width={720} height={144} aria-hidden="true" />;
}
