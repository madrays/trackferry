import type { AcquireBatch, AcquireSongReq, AcquireTask, ListEntry } from '../api';
import { acquireOutcome } from './acquireResult.ts';

export type Candidate = AcquireSongReq & Partial<Pick<ListEntry, 'state' | 'ref' | 'why' | 'by_name'>>;
const active = new Set(['queued', 'downloading', 'tagging', 'scanning']);
export const isTaskActive = (t: AcquireTask) => active.has(t.status);

const norm = (text = '') => text.normalize('NFKC').toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
function identities(song: Candidate) {
  const title = norm(song.title);
  return [!song.by_name && song.key ? song.key : '', title && `${title}\0${norm(song.artist)}`].filter(Boolean);
}

// 确认时按手头的完整列表估算，提交后以服务端查库结果为准。
export function planAcquire(entries: Candidate[], tasks: AcquireTask[]) {
  const reserved = new Map<string, AcquireTask>();
  for (const t of tasks) {
    const saved = t.status === 'done' && acquireOutcome(t) !== 'done';
    const retry = t.status === 'failed' && (t.saved_path || t.want_favorites?.length || t.want_playlists?.length || t.result === 'unsynced');
    if (isTaskActive(t) || saved || retry) {
      for (const key of identities(t)) reserved.set(key, t);
    }
  }
  const seen = new Set<string>();
  const songs: AcquireSongReq[] = [];
  let existing = 0, duplicates = 0, skipped = 0, already_queued = 0, retained = 0;
  for (const e of entries) {
    if (e.state === 'library') { existing++; continue; }
    const keys = identities(e);
    if (!keys.length || e.why || e.state === 'missing' && e.ref?.startsWith('lib:')) { skipped++; continue; }
    const duplicate = keys.some((key) => seen.has(key));
    keys.forEach((key) => seen.add(key));
    if (duplicate) { duplicates++; continue; }
    const t = keys.map((key) => reserved.get(key)).find(Boolean);
    if (t) {
      if (isTaskActive(t)) already_queued++;
      else retained++;
      continue;
    }
    songs.push({ key: e.by_name ? undefined : e.key, title: e.title, artist: e.artist, album: e.album });
  }
  return { songs, existing, duplicates, skipped, already_queued, retained };
}

export function skippedText(b: Pick<AcquireBatch, 'existing' | 'duplicates' | 'skipped' | 'already_queued' | 'retained'>) {
  return [
    b.existing && `曲库已有 ${b.existing}`, b.already_queued && `已排队 ${b.already_queued}`,
    b.duplicates && `重复 ${b.duplicates}`, b.skipped && `需核对 ${b.skipped}`, b.retained && `保留原任务 ${b.retained}`,
  ].filter(Boolean).join(' · ');
}

const resultGroups = [
  { id: 'imported', label: '已入库' },
  { id: 'pending_scan', label: '待扫描' },
  { id: 'failed', label: '未完成' },
] as const;

export const taskGroups = [{ id: 'active', label: '处理中' }, ...resultGroups] as const;

// 入库与回写是两件事。任务仍可重试时，也按歌曲是否已入库归类。
function taskResult(t: AcquireTask) {
  switch (acquireOutcome(t)) {
    case 'done': case 'existed': return 'imported';
    case 'unsynced': return 'unsynced';
    case 'saved': case 'unindexed': return 'pending_scan';
    case 'downloadFailed': case 'failed': return 'failed';
    default: return 'active';
  }
}

export function groupTasks(tasks: AcquireTask[]) {
  const groups: Record<typeof taskGroups[number]['id'], AcquireTask[]> = { active: [], imported: [], pending_scan: [], failed: [] };
  for (const t of tasks) {
    const result = taskResult(t);
    groups[result === 'unsynced' ? 'imported' : result].push(t);
  }
  return groups;
}

export function progressText(b: Pick<AcquireBatch, 'imported' | 'pending_scan' | 'failed' | 'unsynced' | 'submitted' | 'finished'>) {
  if (!b.finished) return `已处理 ${b.imported + b.pending_scan + b.failed + b.unsynced} / ${b.submitted}`;
  const counts = { ...b, imported: b.imported + b.unsynced };
  return resultGroups.map(({ id, label }) => `${label} ${counts[id]}`).join(' · ');
}

export function legacyProgress(receipts: AcquireTask[], recent: AcquireTask[]) {
  const latest = new Map(recent.map((t) => [t.id, t]));
  const counts = { imported: 0, pending_scan: 0, unsynced: 0, failed: 0, missing: 0 };
  const tasks: AcquireTask[] = [];
  for (const receipt of receipts) {
    const t = latest.get(receipt.id) ?? receipt;
    if (isTaskActive(t) && !latest.has(t.id)) { counts.missing++; continue; }
    tasks.push(t);
    const result = taskResult(t);
    if (result !== 'active') counts[result]++;
  }
  return { ...counts, submitted: receipts.length, tasks, finished: !counts.missing && !tasks.some(isTaskActive) };
}

// 旧服每批 50 首，长元数据还要按实际请求字节数拆分。不确定是否收到时停下。
export async function submitLegacy(songs: AcquireSongReq[], send: (chunk: AcquireSongReq[]) => Promise<AcquireTask[]>) {
  const encoder = new TextEncoder();
  const confirmed = new Map<string, AcquireTask>();
  let sent = 0, pending = 0;
  try {
    while (sent < songs.length) {
      const chunk = songs.slice(sent, sent + 50);
      while (encoder.encode(JSON.stringify({ songs: chunk })).length > 512 * 1024) {
        if (chunk.length === 1) throw new Error('这首歌的信息过长');
        chunk.pop();
      }
      pending = chunk.length;
      const reply = await send(chunk);
      if (reply.length !== pending || reply.some((t) => !t.id || !(isTaskActive(t) || ['done', 'failed', 'existed'].includes(t.status)))) throw new Error('服务器未确认整批任务');
      reply.forEach((t) => confirmed.set(t.id, t));
      sent += pending;
      pending = 0;
    }
  } catch (e) {
    return { tasks: [...confirmed.values()], error: `已确认 ${sent} 首 · 未确认 ${pending} 首 · 未提交 ${songs.length - sent - pending} 首。${(e as Error).message}` };
  }
  return { tasks: [...confirmed.values()] };
}
