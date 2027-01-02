import type { ListEntry, SongRef, WriteTarget } from './api';
import { MAX_BATCH_SONGS, playlistReplies, type PlaylistReply } from './batchSelection.ts';

export const LOCAL_LIST_LIMIT = 2000;
export const songKey = (s: SongRef) => s.track_id ? 't:' + s.track_id : 'o:' + s.key;
export function uniqueSongs(songs: SongRef[]) {
  const seen = new Set<string>();
  return songs.filter((song) => {
    const key = songKey(song);
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

type BatchAPI = {
  playlist(id: string): Promise<{ entries: ListEntry[]; total: number; read_only?: boolean }>;
  addTracksToPlaylists(ids: string[], songs: SongRef[]): Promise<{ targets: WriteTarget[] }>;
};
type Target = { id: string; remaining: SongRef[]; check: boolean; partial: number; added: number; unchanged: number; message?: string };

// 一次操作共用一份曲目顺序，每张歌单单独记断点。只在回执不足以确定具体歌曲时回读。
export function playlistBatch(ids: string[], input: SongRef[], api: BatchAPI, current: () => boolean) {
  const songs = uniqueSongs(input);
  const targets: Target[] = ids.map((id) => ({ id, remaining: songs, check: false, partial: 0, added: 0, unchanged: 0 }));
  const guard = () => { if (!current()) throw new Error('登录或播放权限已变化'); };

  async function reconcile(t: Target) {
    guard();
    const { entries, total, read_only } = await api.playlist(t.id);
    guard();
    if (read_only) throw new Error('歌单已变为只读');
    if (!Array.isArray(entries) || entries.length !== total || entries.some((e) => !e?.track?.id && !e?.key && !e?.ref?.startsWith('on:'))) {
      throw new Error('没能读全歌单，请稍后再核对');
    }
    const known = new Set<string>();
    for (const e of entries) {
      if (e.track?.id) known.add(songKey({ track_id: e.track.id }));
      if (e.key) known.add(songKey({ key: e.key }));
      if (e.ref?.startsWith('on:')) known.add(songKey({ key: e.ref.slice(3) }));
    }
    // 部分回执给出了成功数但没有逐首编号。读到的本批编号至少要对得上该计数。
    const matched = t.remaining.slice(0, MAX_BATCH_SONGS).filter((s) => known.has(songKey(s))).length;
    if (matched < t.partial) throw new Error('已确认的歌曲还没读全，请稍后再核对');
    const next = t.remaining.filter((s) => !known.has(songKey(s)));
    t.unchanged += t.remaining.length - next.length - t.partial;
    t.partial = 0;
    t.remaining = next;
    t.check = false;
    t.message = '';
  }

  return async (retry?: string): Promise<PlaylistReply[]> => {
    let active = targets.filter((t) => t.remaining.length && (!retry || retry === t.id));
    if (retry && active[0]?.check) {
      try { await reconcile(active[0]); }
      catch (e) { active[0].message = (e as Error).message; active = []; }
    }
    // 初次同批写同名的多张歌单，重试只处理用户点的那一张。
    while (active.length && active[0].remaining.length) {
      guard();
      const part = active[0].remaining.slice(0, MAX_BATCH_SONGS);
      const names = active.map((t) => t.id);
      let replies: PlaylistReply[];
      try {
        const r = await api.addTracksToPlaylists(names, part);
        replies = playlistReplies(names, r.targets ?? []);
      } catch (e) { replies = playlistReplies(names, [], [], (e as Error).message); }
      guard();
      active = active.filter((t, i) => {
        const r = replies[i];
        const { added = 0, unchanged = 0 } = r;
        if ([added, unchanged].every((n) => Number.isInteger(n) && n >= 0) && added + unchanged <= part.length) {
          t.added += added;
          t.unchanged += unchanged;
          t.partial = added + unchanged;
        }
        if (['changed', 'unchanged'].includes(r.status) && !r.failed && !r.queued && t.partial === part.length) {
          t.partial = 0;
          t.remaining = t.remaining.slice(part.length);
          t.message = '';
          return t.remaining.length > 0;
        }
        t.check = !(r.status === 'failed' && part.length === 1 && !added && !unchanged);
        t.message = r.message || '写入结果待核对';
        return false;
      });
    }
    return targets.map(({ id, remaining, check, added, unchanged, message }) => ({
      id, name: '', added, unchanged, message,
      status: check ? 'unconfirmed' : remaining.length ? 'failed' : added ? 'changed' : 'unchanged',
      failed: check ? undefined : remaining.length,
    }));
  };
}
