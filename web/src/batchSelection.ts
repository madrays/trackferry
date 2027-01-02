import type { WriteTarget } from './api';

export const MAX_BATCH_SONGS = 2000;

export function toggleSelection(selected: ReadonlySet<number>, id: number): Set<number> {
  const next = new Set(selected);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  return next;
}

/** Whether "select all" should now clear: everything is picked, or as much as the limit allows. */
export function selectionFilled(selected: ReadonlySet<number>, ids: readonly number[], limit = Infinity): boolean {
  if (ids.length === 0) return false;
  if (ids.every((id) => selected.has(id))) return true;
  return selected.size >= limit && ids.some((id) => selected.has(id));
}

/** Selects every id in order, up to limit; when already filled, clears them instead. */
export function toggleAllSelection(selected: ReadonlySet<number>, ids: readonly number[], limit = Infinity): Set<number> {
  if (ids.length === 0) return new Set(selected);
  const next = new Set(selected);
  if (selectionFilled(selected, ids, limit)) {
    for (const id of ids) next.delete(id);
  } else {
    for (const id of ids) {
      if (next.size >= limit) break;
      next.add(id);
    }
  }
  return next;
}

export function pruneSelection(selected: ReadonlySet<number>, validIds: readonly number[]): Set<number> {
  if (selected.size === 0) return new Set();
  const valid = new Set(validIds);
  const next = new Set<number>();
  for (const id of selected) {
    if (valid.has(id)) next.add(id);
  }
  return next;
}

export function orderedSelectedIds(tracks: readonly { id: number }[], selected: ReadonlySet<number>): number[] {
  const out: number[] = [];
  const seen = new Set<number>();
  for (const t of tracks) {
    if (selected.has(t.id) && !seen.has(t.id)) {
      seen.add(t.id);
      out.push(t.id);
    }
  }
  return out;
}

export type PlaylistReply = Omit<WriteTarget, 'status'> & { status: WriteTarget['status'] | 'unconfirmed' };

export interface PlaylistResult {
  action: 'list' | 'progress' | 'retry';
  title: string;
  detail: string;
}

// 单曲接口只给状态。批量接口的状态表示整张歌单，不能用请求首数补齐缺失的计数。
export function playlistResults(t: PlaylistReply, single: boolean, autoScan?: boolean): PlaylistResult[] {
  const count = (value: number | undefined, status: WriteTarget['status']) =>
    value ?? (single && t.status === status ? 1 : 0);
  const added = count(t.added, 'changed');
  const existing = count(t.unchanged, 'unchanged');
  const queued = count(t.queued, 'queued');
  const rows: PlaylistResult[] = [];
  const done = [
    added > 0 ? `已加入 ${added} 首` : t.status === 'changed' ? '已加入' : '',
    existing > 0 ? `${existing} 首已在歌单中` : t.status === 'unchanged' ? '已在歌单中' : '',
  ].filter(Boolean).join('，');
  if (done) rows.push({ action: 'list', title: done, detail: '' });
  if (queued > 0 || t.status === 'queued') {
    rows.push({
      action: 'progress', title: queued > 0 ? `${queued} 首正在转存` : '正在转存',
      detail: autoScan === false ? '自动扫描已关闭，扫描曲库后请手动加入' : autoScan ? '入库后自动加入' : '',
    });
  }
  if (t.status === 'unconfirmed' || t.status === 'failed' || t.status === 'skipped' || t.failed || !rows.length) {
    rows.push({
      action: 'retry',
      title: t.failed ? `${t.failed} 首未加入` : t.status === 'failed' || t.status === 'skipped' ? '未加入' : '未确认加入',
      detail: t.message?.trim() ?? '',
    });
  }
  return rows;
}

/** 只替换本次提交的目标。漏回或重复的编号没有唯一结果，不能抹掉其他歌单已确认的结果。 */
export function playlistReplies(ids: string[], replies: WriteTarget[], previous: PlaylistReply[] = [], reason = ''): PlaylistReply[] {
  const next = new Map(previous.map((t) => [t.id, t]));
  for (const id of ids) {
    const matches = replies.filter((t) => t?.id === id);
    const t = matches[0];
    next.set(id, matches.length === 1 && ['changed', 'unchanged', 'queued', 'failed', 'skipped'].includes(t.status)
      ? t : { id, name: '', status: 'unconfirmed', message: reason || '未收到有效的写入结果' });
  }
  return [...next.values()];
}
