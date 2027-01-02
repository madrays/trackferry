import type { Collection, ListEntry } from './api';

export type EntryFilter = 'all' | 'library' | 'missing' | 'playable';

export function playableEntry(e: ListEntry) {
  return !e.why && (e.state === 'library' ? !!e.track?.id : e.state === 'online' && !!e.key);
}

export function matchesEntry(e: ListEntry, filter: EntryFilter) {
  switch (filter) {
    case 'library': return e.state === 'library';
    case 'missing': return e.state === 'online' || e.state === 'missing';
    case 'playable': return playableEntry(e);
    default: return true;
  }
}

export function entryCollection(id: string, filter: EntryFilter): Collection {
  return { source: 'playlist', id, only: filter === 'library' ? 'library' : filter === 'missing' ? 'online' : undefined };
}

export function playCount(entries: ListEntry[], filter: EntryFilter) {
  return new Set(entries.filter((e) => matchesEntry(e, filter) && playableEntry(e))
    .map((e) => e.track?.id ?? e.key)).size;
}
