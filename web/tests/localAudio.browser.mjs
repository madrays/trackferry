// 测试信号只在回环假服务生成。走真实媒体元素、均衡器和画布。
import assert from 'node:assert/strict';
import { build } from 'vite';
import { launchBrowser } from './browser.mjs';
import { NAS } from './nas.mjs';

const entry = '/audio-test.tsx';
const bundled = await build({ configFile: false, publicDir: false, logLevel: 'error',
  define: { 'process.env.NODE_ENV': '"production"' },
  build: { write: false, lib: { entry, formats: ['iife'], name: 'audioTest' } },
  plugins: [{ name: 'local-audio', resolveId: (id) => id === entry ? entry : null,
    load: (id) => id === entry ? `
      import { createRoot } from 'react-dom/client';
      import * as h from '/src/here.ts';
      import { Spectrum } from '/src/components/Spectrum.tsx';
      import React from 'react';
      Object.assign(window, h, { mount() { createRoot(document.querySelector('main')).render(<Spectrum/>); } });
    ` : null }],
});
const code = [bundled].flat()[0].output.find((x) => x.type === 'chunk').code;

function signal(hz, seconds = 12) {
  const rate = 24000, length = rate * seconds * 2;
  const buf = Buffer.alloc(length + 44);
  buf.write('RIFF'); buf.writeUInt32LE(36 + length, 4); buf.write('WAVEfmt ', 8);
  buf.writeUInt32LE(16, 16); buf.writeUInt16LE(1, 20); buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(rate, 24); buf.writeUInt32LE(2 * rate, 28); buf.writeUInt16LE(2, 32);
  buf.writeUInt16LE(16, 34); buf.write('data', 36); buf.writeUInt32LE(length, 40);
  for (let i = 0; i < length / 2; i++) buf.writeInt16LE(Math.round(400 * Math.sin(i * 2 * Math.PI * hz / rate)), 44 + i * 2);
  return buf;
}
const browser = await launchBrowser();
try {
  const p = await browser.newPage();
  const nas = new NAS();
  p.on('pageerror', (e) => console.error(e));
  p.setDefaultTimeout(6000);
  await p.route('**/*', (r) => {
    const req = r.request(), u = new URL(req.url());
    if (req.isNavigationRequest()) return r.fulfill({ contentType: 'text/html', body: '<main></main>' });
    if (u.pathname.startsWith('/api/client/v1/play-sessions')) {
      const { status, json } = nas.http(req.method(), u.pathname + u.search, req.postDataJSON());
      return r.fulfill({ status, json });
    }
    if (u.pathname === '/api/tech') {
      return r.fulfill({ json: u.searchParams.get('track') === '1' ? { replay_gain_db: -20, replay_peak: .8 } : {} });
    }
    if (u.pathname === '/api/here/audio') {
      const body = signal(u.searchParams.get('track') === '1' ? 220 : 5000);
      const start = Number(req.headers().range?.match(/bytes=(\d+)/)?.[1] || 0);
      return r.fulfill({ status: 206, contentType: 'audio/wav', body: body.subarray(start),
        headers: { 'X-TrackFerry-Preload': '1', 'Content-Length': String(body.length - start), 'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${start}-${body.length - 1}/${body.length}` } });
    }
    return r.fulfill({ json: {} });
  });
  await p.goto('http://127.0.0.1/');
  await p.addScriptTag({ content: code });
  await p.evaluate(() => {
    window.startTest = () => playSongsHere('测试', [1, 2].map((id) => trackHere({ id, title: '测试' + id, artist: '测试', duration_ms: 12000 })));
    startTest();
    window.peak = () => {
      const c = document.querySelector('canvas');
      if (!c) return -1;
      const pixels = c.getContext('2d').getImageData(0, 0, c.width, c.height).data;
      for (let i = 3; i < pixels.length; i += 4) if (pixels[i]) return (i >> 2) % c.width;
      return -1;
    };
    window.hide = (hidden) => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: hidden });
      document.dispatchEvent(new Event('visibilitychange'));
    };
  });
  await p.waitForFunction(() => hereNow().on && !hereNow().waiting);
  assert.equal(await p.evaluate(() => here.analyse()), undefined);
  await p.evaluate(() => { here.wave(true); mount(); });
  await p.waitForFunction(() => peak() >= 0 && peak() < 360);
  await p.evaluate(() => {
    const tap = here.analyse();
    const data = new Float32Array(tap.node.fftSize);
    window.amplitude = () => { tap.node.getFloatTimeDomainData(data); return Math.max(...data); };
    here.normalize(true);
  });
  await p.waitForFunction(() => amplitude() > .0001 && amplitude() < .002);
  await p.evaluate(() => here.toggle());
  await p.waitForFunction(() => peak() < 0);
  await p.evaluate(() => { here.seek(4000); here.toggle(); });
  await p.waitForFunction(() => peak() >= 0 && hereNow().at >= 3900);
  await p.evaluate(() => hide(true));
  assert.equal(await p.evaluate(() => peak()), -1);
  await p.evaluate(() => { hide(false); here.next(); });
  await p.waitForFunction(() => peak() > 360 && amplitude() > .007);
  console.log('本机真实音频：频段、暂停、拖动、切歌、隐藏、增益和无标签回退通过');
  await p.evaluate(async () => {
    await bindPlayer({ authenticated: true, server_id: 'demo', user: { id: 9 } });
    setPreload({ network: 'all' });
    here.normalize(false);
    here.fade(2);
    here.mode('loop');
    window.voices = [];
    const play = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function() {
      voices.push(this);
      return play.call(this);
    };
    startTest();
  });
  p.setDefaultTimeout(16000);
  await p.waitForFunction(() => voices.length === 2 && voices[1].currentTime > .15);
  assert.deepEqual(await p.evaluate(() => [hereSong(hereNow()).track_id, voices[0].paused, voices[1].paused]), [1, false, false]);
  await p.waitForFunction(() => hereSong(hereNow()).track_id === 2);
  const joined = await p.evaluate(() => [hereNow().at, voices.length, document.querySelector('audio') === voices[1], voices[0].paused]);
  assert.ok(joined[0] > 800 && joined[0] < 2500, String(joined));
  assert.deepEqual(joined.slice(1), [2, true, true]);
  await p.evaluate(() => { here.toggle(); here.seek(4000); });
  await p.waitForFunction(() => !hereNow().on && !hereNow().seeking && hereNow().at >= 3900);
  await p.evaluate(() => { here.toggle(); });
  await p.waitForFunction(() => voices.length === 4 && voices[3].currentTime > .1);
  await p.evaluate(() => sleepAfter('song'));
  await p.waitForFunction(() => voices[3].paused && !hereNow().on);
  assert.deepEqual(await p.evaluate(() => [hereSong(hereNow()).track_id, voices.length]), [2, 4]);
  console.log('本机切歌淡化：两路交叠，歌词时钟接续，未二次起播，暂停和定位仍生效');
} finally { await browser.close(); }
