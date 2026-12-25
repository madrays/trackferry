import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { gather } from '../src/chain.ts';
import type { Story } from '../src/story.ts';

const story = (key: string, deviceId: string, auto = false, kind: Story['kind'] = auto ? 'push' : 'command') => ({ key, deviceId, auto, kind, run: null }) as Story;

test('三台音箱各连播一百首，口令仍在，连播各收成一条', () => {
  const songs = Array.from({ length: 300 }, (_, i) => story(`r${300 - i}`, `d${i % 3}`, true));
  const rows = gather([...songs, story('c1', 'd0')]);
  assert.deepEqual(rows.map((r) => [r.chain, r.songs.length]), [[true, 100], [true, 100], [true, 100], [false, 1]]);
});

type Case = { name: string; flows: { id: string; device: string; auto?: boolean }[]; rows: { key: string; chain: boolean; flows: string[] }[] };
const { cases } = JSON.parse(readFileSync(new URL('../../native-core/testdata/flow_chains.json', import.meta.url), 'utf8')) as { cases: Case[] };
for (const c of cases) test(c.name, () => {
  const rows = gather(c.flows.map((f) => story(f.id, f.device, f.auto)));
  assert.deepEqual(rows.map((r) => ({ key: r.key, chain: r.chain, flows: r.songs.map((s) => s.key) })), c.rows);
});
