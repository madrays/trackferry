import type { EntryFilter } from '../entryFilter';

const filters = [ ['all', '全部'], ['library', '库内'], ['missing', '缺歌'], ['playable', '可播'] ] as const;

export function EntryFilters({ value, select, count }: { value: EntryFilter; select: (v: EntryFilter) => void; count: number }) {
  return <div className="bd-filter" role="group" aria-label="筛选歌曲">
    {filters.map(([v, label]) => <button key={v} type="button" aria-pressed={value === v}
      aria-label={v === 'all' ? label : '只看' + label} onClick={() => select(v)}>{label}</button>)}
    <span className="num muted" aria-live="polite">{count} 首</span>
  </div>;
}
