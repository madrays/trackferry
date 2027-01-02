import { useEffect, useRef, useState } from 'react';
import { api } from '../api';
import { experienceVersion } from '../experience';
import { here } from '../here';
import { partName, queueParts, queueWriter } from '../queueSave';
import { listsChanged } from './Heart';
import { Sheet } from './Sheet';

export function SaveQueue({ initial, onClose }: { initial: string; onClose: () => void }) {
  const [name, setName] = useState(initial.slice(0, 40));
  const [snapshot, setSnapshot] = useState<ReturnType<typeof queueParts> & { version: string }>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(0);
  const [owner] = useState(experienceVersion);
  const write = useRef<ReturnType<typeof queueWriter> | undefined>(undefined);
  useEffect(() => {
    const request = new AbortController();
    here.whole(request.signal).then(({ songs, version }) => {
      if (!request.signal.aborted) setSnapshot({ ...queueParts(songs), version });
    }).catch((e) => { if (!request.signal.aborted) setError(e.message); });
    return () => request.abort();
  }, []);
  const total = snapshot?.parts.length ?? 0;
  const done = total > 0 && saved === total;
  const save = async () => {
    if (!snapshot || !total || !name.trim() || busy || done) return;
    const current = () => experienceVersion() === owner && snapshot.version === here.findVersion;
    write.current ??= queueWriter(api, current, snapshot.parts, name, (title) => confirm(`上次新建结果不明，继续写入本地空歌单「${title}」？`));
    setBusy(true);
    setError('');
    let completed = saved;
    try { await write.current((n) => { completed = n; setSaved(n); }); }
    catch (e) {
      if ((e as { code?: string }).code === 'bad_name' && !completed) write.current = undefined;
      setError((e as Error).message);
    }
    finally { setBusy(false); if (experienceVersion() === owner) listsChanged(); }
  };
  return <Sheet title="存成本地歌单" onClose={() => { if (!busy) onClose(); }}>
    {!snapshot && !error && <p className="center"><span className="spinner" /></p>}
    {snapshot && <form className="new-list" onSubmit={(e) => { e.preventDefault(); void save(); }}>
      <label>歌单名称<input maxLength={40} value={name} onChange={(e) => setName(e.target.value)} disabled={!!write.current} /></label>
      <span className="num" role="status">{done ? '已保存' : ''}{snapshot.count} 首 · 跳过 {snapshot.skipped} 首 · {total} 张</span>
      {total > 1 && <ol className="queue-parts">{snapshot.parts.map((part, i) =>
        <li key={i}><span>{partName(name, i, total)}</span><span className="num">{saved > i ? '✓ ' : ''}{part.length} 首</span></li>)}</ol>}
      <div className="new-list-actions">
        <button type="button" className="btn btn-small btn-quiet" onClick={onClose} disabled={busy}>{done ? '完成' : '取消'}</button>
        {!done && <button className="btn btn-small btn-primary" disabled={!total || !name.trim() || busy}>
          {busy ? `保存中 ${saved + 1}/${total}` : write.current ? '继续保存' : `创建 ${total} 张歌单`}
        </button>}
      </div>
    </form>}
    {error && <p className="field-error" role="alert">{error}</p>}
  </Sheet>;
}
