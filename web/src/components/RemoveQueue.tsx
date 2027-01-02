import { useEffect, useMemo, useState } from 'react';
import { here } from '../here';
import { songID } from '../playlist';
import { within } from '../search-results';
import { selectionFilled, toggleAllSelection, toggleSelection } from '../batchSelection';
import { Filter } from './Filter';
import { More, useGrow } from './More';
import { Sheet } from './Sheet';

type Snapshot = Awaited<ReturnType<typeof here.whole>>;

export function RemoveQueue({ onClose }: { onClose: () => void }) {
  const [snapshot, setSnapshot] = useState<Snapshot>();
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState(new Set<number>());
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const { shown, grow, reset } = useGrow();
  useEffect(() => {
    const request = new AbortController();
    here.whole(request.signal).then((result) => {
      if (!result.session) setError('请连接支持播放列表的服务端');
      else setSnapshot(result);
    }).catch((e) => { if (!request.signal.aborted) setError(e.message); });
    return () => request.abort();
  }, []);
  const rows = useMemo(() => within(snapshot?.songs ?? [], query), [snapshot, query]);
  const slots = rows.filter((x) => x.slot !== snapshot?.at).map((x) => x.slot!);
  const hidden = selected.size - slots.filter((slot) => selected.has(slot)).length;
  const remove = async () => {
    if (!snapshot || !selected.size || busy) return;
    if (hidden && !confirm(`还有 ${hidden} 首不在搜索结果中，确定一起移出这 ${selected.size} 首？`)) return;
    setBusy(true);
    const songs = snapshot.songs.filter((x) => selected.has(x.slot!));
    try {
      await here.removeMany(snapshot.version, songs);
      onClose();
    } catch (e) {
      setError((e as Error).message);
      const latest = await here.whole().catch(() => null);
      if (!latest || latest.session !== snapshot.session || latest.at !== snapshot.at) {
        setSnapshot(undefined);
        setSelected(new Set());
      } else {
        const old = new Map(songs.map((x) => [x.slot, songID(x)]));
        setSelected(new Set(latest.songs.filter((x) => old.get(x.slot) === songID(x)).map((x) => x.slot!)));
        setSnapshot(latest);
      }
    } finally { setBusy(false); }
  };
  return <Sheet title="批量移出" onClose={() => { if (!busy) onClose(); }}
    footer={snapshot && <footer className="batch-busy">
      <button className="btn btn-small" type="button" disabled={busy || !slots.length}
        onClick={() => setSelected(toggleAllSelection(selected, slots))}>{selectionFilled(selected, slots) ? '取消全选' : query ? '全选结果' : '全选'}</button>
      <button className="btn btn-small btn-primary" type="button" disabled={busy || !selected.size} onClick={remove}>
        {busy ? '移出中' : `移出 ${selected.size} 首`}
      </button>
    </footer>}>
    {error && <p role="alert" className="field-error">{error}</p>}
    {!snapshot && !error && <p className="center"><span className="spinner" /></p>}
    {snapshot && <>
      <Filter q={query} setQ={(q) => { reset(); setQuery(q); }} label="搜索歌名、歌手、专辑" />
      {!rows.length && <p className="center">没有找到</p>}
      <div className="picks">{rows.slice(0, shown).map((x) =>
        <button type="button" key={x.slot} disabled={busy || x.slot === snapshot.at} aria-pressed={selected.has(x.slot!)}
          onClick={() => setSelected(toggleSelection(selected, x.slot!))}>
          <span><b>{x.title}</b><small>{x.artist}</small></span>
          {x.slot === snapshot.at ? <small>当前</small> : <i aria-hidden="true">{selected.has(x.slot!) ? '✓' : '○'}</i>}
        </button>)}</div>
      {shown < rows.length && <More onMore={grow} />}
    </>}
  </Sheet>;
}
