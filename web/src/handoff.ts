import { api, type PlayMode, type QueueScope, type RelayFrom, type TVRef, type TVTrack } from './api';
import { currentPick, HERE, watchPick } from './ear';
import { experienceVersion, remoteEnabled } from './experience';
import { correctHere, hereSong, hereNow, hereTransfer, holdPreload, receiveHere } from './here';
import { onSpeaker, type Flow } from './live';
import { commandTV, refreshTVOutputs, tvID, tvPosition } from './tv';
import { setTook } from './took';

export function checkedSpeaker(flows: Flow[], id: string) {
  const f = onSpeaker(flows, id);
  return (f?.run?.song?.track_id || f?.run?.song?.online) && (f.player?.phase === 'paused' || f.player?.phase === 'playing' && f.player.ours) ? f : null;
}

type Sent = { items: TVRef[]; index: number } | { from: RelayFrom; index?: -1 };

type Scope = QueueScope & { mode: PlayMode };
type Receipt = { took?: string; skipped?: number; undo?: () => Promise<boolean> };
const validRun = (id?: number): id is number => typeof id === 'number' && Number.isSafeInteger(id) && id > 0;
const validID = (id?: string): id is string => typeof id === 'string' && !!id.trim();

function sendSpeaker(target: string, queue: Sent, at: number, scope: Scope, signal?: AbortSignal) {
  if ('items' in queue && queue.items.some((item) => !item.id && !item.online)) throw new Error('队列里有一首歌说不清是哪首');
  return api.speakerReceive(target, queue, Math.round(at), scope, signal);
}

// 请求一经发出就等回执。不能用后来查到的队列、歌曲或播放编号代替这次回执。
async function startTarget(target: string, queue: Sent, at: number, scope: Scope): Promise<Receipt> {
  const tv = tvID(target);
  if (tv) {
    const reply = await api.tvHandoff(tv, { action: 'load', ...queue, position_ms: Math.round(at), ...scope });
    if (reply?.confirmed !== true) throw new Error('目标设备未确认接力，原设备继续播放');
    const load = reply.command?.id;
    const receipt: Receipt = { skipped: reply.skipped };
    if (validID(load)) receipt.undo = async () => (await api.tvHandoff(tv, { action: 'pause', load_id: load }))?.confirmed === true;
    return receipt;
  }
  const reply = await sendSpeaker(target, queue, at, scope);
  const run = reply?.run_id;
  // 旧版音箱接口也在确认后才返回 200，当时只有 run_id 和 took。
  if (!reply || (reply.confirmed === undefined ? !validRun(run) : reply.confirmed !== true))
    throw new Error('音箱未确认接力，原设备继续播放');
  const receipt: Receipt = { took: reply.took, skipped: reply.skipped };
  if (validRun(run)) receipt.undo = async () => {
    await api.speakerHandoffPause(target, run, undefined, true);
    return true;
  };
  return receipt;
}

// 从点选目标（包括读取来源的时间）一直到界面切过去，只允许最后一次接力生效。
let revision = 0;
export function cancelHandoff() { revision++; }
export function beginHandoff() {
  const mine = ++revision, owner = experienceVersion();
  const sameLogin = () => owner === experienceVersion() && remoteEnabled();
  return { sameLogin, current: () => revision === mine && sameLogin() };
}

let pick = currentPick();
watchPick(() => {
  if (pick !== currentPick()) { pick = currentPick(); cancelHandoff(); }
});
addEventListener('pagehide', cancelHandoff);

// 登录 Cookie 由浏览器管理。主动退出时，给所有已发出的接力机会在原登录下收尾。
const waitMs = 26_000;
const pending = new Set<Promise<void>>();
export async function finishHandoffs() {
  cancelHandoff();
  if (!pending.size) return;
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    await Promise.race([Promise.allSettled(pending), new Promise<void>((resolve) => { timer = setTimeout(resolve, waitMs); })]);
  } finally { clearTimeout(timer); }
}

export class HandoffWarning extends Error {
  readonly warning: string;
  constructor(reason: string, warning: string) {
    super(reason + '，' + warning + '，请检查目标设备的播放状态');
    this.warning = warning;
  }
}

async function completeMove(taken: Taken, receipt: Receipt, signal: AbortSignal, { current, sameLogin }: ReturnType<typeof beginHandoff>, late: boolean) {
  let withdrawing: Promise<boolean> | undefined;
  const undo = () => {
    if (receipt.undo && sameLogin()) withdrawing ??= receipt.undo().catch(() => false);
  };
  const wanted = () => !late && current() && !signal.aborted;
  let reason = late ? '接力超时' : '接力已取消';
  if (wanted()) {
    // 原设备确认暂停也可能要等。取消或关页时，已有编号就立即撤回。
    signal.addEventListener('abort', undo);
    window.addEventListener('pagehide', undo);
    try {
      await taken.release(signal);
      if (wanted()) {
        setTook(receipt.took, receipt.skipped);
        return;
      }
    } catch (error) {
      if (wanted()) reason = error instanceof Error && error.message || '原设备未确认暂停';
    } finally {
      signal.removeEventListener('abort', undo);
      window.removeEventListener('pagehide', undo);
    }
  }
  if (!sameLogin()) throw new DOMException('登录状态已变化', 'AbortError');
  if (!receipt.undo) throw new HandoffWarning(reason, '服务端未返回播放编号');
  undo();
  if (!await withdrawing) throw new HandoffWarning(reason, '未确认撤回');
  throw new Error(reason + '，已撤回这次播放');
}

/** What one output plays, ready to be moved; release pauses it once the target plays. */
/** relay: its list is too long to come here; refs and tracks hold only the song that is on, and
 *  the server hands the list on itself. */
export interface Taken extends QueueScope {
  source: string; relay?: RelayFrom; refs: TVRef[]; tracks?: TVTrack[]; index: number; at: number; mode: PlayMode; playing: boolean; read: number;
  isCurrent?: () => boolean;
  release: (signal?: AbortSignal) => Promise<void>;
}

const refOf = (t: TVTrack): TVRef => (t.online ? { online: t.online, title: t.title, artist: t.artist } : { id: t.id });

/** Reads what source plays: HERE, a speaker, or a television (tv:…). */
export async function take(source: string, signal?: AbortSignal): Promise<Taken> {
  const read = Date.now();
  if (source === HERE) {
    const t = hereTransfer();
    if (!t) throw new Error('等本机开始播放后再切换');
    const resume = t.relay && holdPreload(signal);
    const relay = await t.relay?.().finally(resume);
    return { source, relay, refs: t.items, index: t.index, at: t.position_ms, mode: t.mode, drift: t.drift, list: t.list, playlist_id:t.playlist_id, session_ms:t.session_ms, playing: true, read,
      isCurrent: t.isCurrent, release: async () => { if (!t.pauseIfCurrent()) throw new Error('本机播放已变化'); } };
  }
  const tv = tvID(source);
  if (tv) {
    const { playback: p, items, whole } = await api.tvSnapshot(tv, signal);
    const index = whole === false ? 0 : p.index;
    if (!items[index] || p.phase === 'buffering' || !validID(p.revision) || !validID(p.entry)) throw new Error('电视还没有可接续的播放');
    // tvPosition counts up to this moment, so the time the answer took is not counted twice.
    return { source, relay: whole === false ? { output: source, revision: p.revision, entry: p.entry } : undefined, refs: items.map(refOf), tracks: items, index, at: tvPosition(p), mode: p.mode, drift: p.drift ?? false, list: p.list, playlist_id:p.playlist_id, session_ms:p.session_ms, playing: p.phase === 'playing', read: Date.now(), release: (s) => commandTV(tv, { action: 'pause', revision: p.revision, entry: p.entry }, s) };
  }
  const asked = Date.now();
  const s = await api.speakerHandoff(source, signal);
  if (!validRun(s.run_id)) throw new Error('服务端未返回原音箱的播放编号，无法安全接力');
  // The server reads the position while answering: halfway between asking and the answer.
  return { source, relay: s.whole === false ? { output: source, run_id: s.run_id } : undefined, refs: s.items, tracks: s.tracks, index: s.index, at: s.position_ms, mode: s.mode, drift: s.drift ?? false, list: s.list, playlist_id:s.playlist_id, session_ms:s.session_ms, playing: true, read: asked + (Date.now() - asked) / 2, release: (sig) => api.speakerHandoffPause(source, s.run_id, sig) };
}

const sameSong = (a?: TVRef, b?: TVRef) => !!a && !!b && (a.id ? a.id === b.id : !!a.online && a.online === b.online);

/**
 * Moves what was taken to target; the source pauses only once the target plays.
 * To HERE it must be called inside the tap that asked for it, so taken has to be read before.
 */
export async function give(taken: Taken, target: string, signal: AbortSignal, move = beginHandoff()) {
  signal.throwIfAborted();
  if (!move.current()) throw new DOMException('接力已取消', 'AbortError');
  if (taken.isCurrent && !taken.isCurrent()) throw new Error('本机播放已变化');
  const { refs, tracks, index, mode, drift, list } = taken;
  const scope = { mode, drift, list, playlist_id:taken.playlist_id, session_ms:taken.playlist_id ? Date.now() : undefined };
  const at = Math.max(0, taken.at + (taken.playing ? Date.now() - taken.read : 0));
  if (target === HERE) {
    if (!tracks) throw new Error('本机已经在放了');
    const resume = holdPreload(signal);
    try { await receiveHere(tracks, index, at, scope, signal, () => taken.release(signal), taken.relay); }
    finally { resume(); }
    const released = Date.now(), key = hereSong(hereNow())?.key;
    // Self-healing: the source now stands where it stopped; this device follows if it is far off.
    // The pause takes a moment to show there, so it is looked at a few times before giving up.
    // Only a television says whether it has stopped; a speaker is taken to have stopped where asked.
    if (key && tvID(taken.source)) void (async () => {
      for (let n = 0; n < 6 && !signal.aborted; n++) {
        const again = await take(taken.source, signal).catch(() => null);
        if (again && !again.playing) {
          if (again.index === index && sameSong(again.refs[index], refs[index])) correctHere(again.at + (Date.now() - released), key);
          break;
        }
        await new Promise((r) => setTimeout(r, 500));
      }
    })();
    return;
  }
  const resume = taken.source === HERE ? holdPreload(signal) : undefined;
  // 沿用电视原有的等待时间。只结束前台等待，迟到的成功回执仍须按编号撤回。
  const until = Date.now() + waitMs;
  let timer: ReturnType<typeof setTimeout>, expired = false;
  const deadline = new Promise<never>((_, reject) => {
    timer = setTimeout(() => {
      expired = true;
      reject(new HandoffWarning('原设备继续播放', '接力超时'));
    }, waitMs);
  });
  // 整单从过滤后的队首开始。正常接力保留当前条目，含明确点选的第 0 首。
  const queue: Sent = taken.relay ? { from: taken.relay } : { items: refs, index };
  if (index === -1 && taken.relay?.session) queue.index = -1;
  const work = startTarget(target, queue, index === -1 ? 0 : at, scope)
    .then(async (receipt) => {
      clearTimeout(timer);
      await completeMove(taken, receipt, signal, move, expired || Date.now() >= until);
      if (tvID(target)) void refreshTVOutputs().catch(() => {});
    }).finally(() => { clearTimeout(timer); pending.delete(work); });
  pending.add(work);
  try { await Promise.race([work, deadline]); }
  finally { resume?.(); }
}

/**
 * Plays another copy of the song a speaker or television is on: the rest of its list stays,
 * and it goes on from the moment it is at. The queue and position are read fresh, not kept.
 */
export async function swapOn(target: string, ref: TVRef, signal?: AbortSignal) {
  cancelHandoff();
  const t = await take(target, signal);
  if (!t.refs[t.index]) throw new Error('那边已经不在放这首了');
  const at = Math.round(Math.max(0, t.at + (t.playing ? Date.now() - t.read : 0)));
  const refs = t.refs.map((r, i) => (i === t.index ? ref : r));
  const scope = { mode: t.mode, drift: t.drift, list: t.list, playlist_id:t.playlist_id, session_ms:t.playlist_id ? Date.now() : undefined };
  const queue = t.relay ? { from: { ...t.relay, swap: ref } } : { items: refs, index: t.index };
  const tv = tvID(target);
  if (tv) await commandTV(tv, { action: 'load', ...queue, position_ms: at, ...scope }, signal);
  else {
    const sent = await sendSpeaker(target, queue, at, scope, signal);
    setTook(sent.took, sent.skipped);
  }
}
