import type { HereSong, New } from './here';
import { songID } from './playlist.ts';

export type SongGroup = { name: string; songs: New[] };
export const folded = (name?: string) => name?.normalize('NFKC').toLowerCase().replace(/[\p{P}\s]+/gu, '') ?? '';

export function suggestions(queue: HereSong[], index: number, groups: SongGroup[]) {
  const ids = new Set<string>(), names = new Set<string>();
  const accept = (s: New) => {
    const id = songID(s), title = folded(s.title);
    const key = title + '/' + folded(s.artist);
    if (!id || !title || ids.has(id) || names.has(key)) return false;
    ids.add(id);
    names.add(key);
    return true;
  };
  for (const s of queue.slice(Math.max(index - 8, 0), index + 13)) accept(s);
  return groups.flatMap(({ name, songs }) => {
    const chosen: New[] = [];
    for (const s of songs) {
      if (!s.why && accept(s)) chosen.push(s);
      if (chosen.length === 12) break;
    }
    return chosen.length ? [{ name, songs: chosen }] : [];
  });
}
