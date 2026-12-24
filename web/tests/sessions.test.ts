import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import type { PlayMode } from '../src/api.ts';
import { arrange, putNext, step, takeOff, type List, type Slot } from '../src/playlist.ts';

// 和 internal/playlist 共用的用例。和用例不同的，要恰好是 known.web 写的那些。
type Want = { do?: string; at?: string; first?: boolean; not_at?: string; order?: string; songs?: string; heard?: string };
type Step = { op: string; ended?: boolean; songs?: string; song?: string; mode?: PlayMode; count?: number; want: Want };
type Case = { name: string; core?: boolean; start: { songs: string; at?: string; mode: PlayMode }; want?: Want; steps: Step[]; known?: { web?: string } };
const { cases } = JSON.parse(readFileSync(new URL('../../native-core/testdata/sessions.json', import.meta.url), 'utf8')) as { cases: Case[] };

const sorted = (words: string[]) => [...words].sort().join(' ');

function play(c: Case): string {
  let mode = c.start.mode;
  let l: List<Slot> = { songs: c.start.songs.split(' ').map((key, n) => ({ key, n })), i: 0 };
  l.i = Math.max(0, l.songs.findIndex((x) => x.key === c.start.at));
  if (mode === 'shuffle') l = arrange(l, mode);
  const at = () => l.songs[l.i].key, order = () => l.songs.map((x) => x.key);

  // here.ts 的 go()：playlist.ts 只算去哪，随机放到底的重新打乱在那边做。
  const go = (dir: 1 | -1, by: boolean) => {
    const was = at();
    let to = step(l.songs.length, l.i, dir, mode, by);
    if (to === null) return dir === 1 ? 'stop' : 'restart'; // 没有上一首时回到本首开头
    if (dir === 1 && to === 0 && mode === 'shuffle' && l.songs.length > 2) { l = arrange(l, mode); to = 1; }
    l = { ...l, i: to };
    return at() === was ? 'restart' : 'play';
  };
  const act = (s: Step): string => {
    const was = at(), before = order().join(' ');
    switch (s.op) {
      case 'next': return go(1, !s.ended);
      case 'previous': return go(-1, true);
      case 'mode': mode = s.mode!; if (mode !== 'one') l = arrange(l, mode); return 'keep';
      case 'remove': l = takeOff(l, s.song!); return at() === was ? 'keep' : 'play';
      case 'play_next': l = putNext(l, { key: s.songs! }); return order().join(' ') === before ? 'refused' : 'keep';
      case 'append': { // here.ts 的 playHere('last')，这里没有自动接的歌
        const n = Math.max(...l.songs.map((x) => x.n)) + 1;
        const songs = [...l.songs.filter((x) => x.key !== s.songs), { key: s.songs!, n }];
        l = { songs, i: songs.findIndex((x) => x.key === was) };
        return 'keep';
      }
      default: return 'unsupported';
    }
  };
  const diff = (w: Want, did: string, heard: string[]) => {
    if (did === 'unsupported') return '没有这个操作';
    if (w.do && w.do !== did) return `要 ${w.do}，得到 ${did}，当前 ${at()}`;
    if (w.at !== undefined && w.at !== at()) return `当前要 ${w.at}，得到 ${at()}`;
    if (w.first && l.i !== 0) return `当前 ${at()} 该排第一，顺序是 ${order().join(' ')}`;
    if (w.not_at === at()) return `当前不该是 ${at()}`;
    if (w.order !== undefined && w.order !== order().join(' ')) return `顺序要 ${w.order}，得到 ${order().join(' ')}`;
    if (w.songs && sorted(w.songs.split(' ')) !== sorted(order())) return `歌要 ${w.songs}，得到 ${order().join(' ')}`;
    if (w.heard && sorted(w.heard.split(' ')) !== sorted(heard)) return `要听到 ${w.heard}，得到 ${heard.join(' ')}`;
    return '';
  };

  let found = diff(c.want ?? {}, 'keep', []);
  for (const [i, s] of c.steps.entries()) {
    if (found) break;
    const heard = [at()];
    let did = 'keep';
    if (s.op === 'hear') for (let k = 0; k < s.count!; k++) { act({ op: 'next', ended: true, want: {} }); heard.push(at()); }
    else did = act(s);
    const d = diff(s.want, did, heard);
    if (d) found = `第 ${i + 1} 步 ${s.op}：${d}`;
  }
  return found;
}

for (const c of cases.filter((x) => !x.core)) test(`播放列表用例：${c.name}`, () => {
  const found = play(c), known = c.known?.web;
  if (!known) assert.equal(found, '');
  else assert.notEqual(found, '', `和用例已经一致，known 里的 web 该删了：${known}`);
});
