import { useEffect, useState } from 'react';
import { api, type MVFolders } from '../api';
import { FolderPick, troubles } from './FolderPick';
import { Setting } from './Setting';

const icon = <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M4 6.5h16v11H4zM10.4 9.6v4.8l4-2.4z" /></svg>;
const last = (dir: string) => dir.split('/').filter(Boolean).pop() ?? dir;

/** 单独存放的 MV 在哪。和歌放在一起的服务端自己会找，这里不列；只有找不进去时才说一句。 */
export function MVFoldersCard() {
  const [data, setData] = useState<MVFolders | null>(null);
  const [packaged, setPackaged] = useState(false);
  const [adding, setAdding] = useState(false);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [note, setNote] = useState('');
  useEffect(() => {
    api.mvFolders().then(setData, (e: Error) => setError(e.message));
    api.library().then((l) => setPackaged(!!l.packaged), () => {});
  }, []);
  const folders = data?.folders ?? [];
  const shut = (data?.auto ?? []).filter((f) => f.error === 'missing' || f.error === 'denied');
  const save = async (dirs: string[]) => {
    const res = await api.setMVFolders(dirs);
    setData(res);
    setError('');
    setNote(res.covered?.length ? `${res.covered.map((d) => `「${last(d)}」`).join('、')}这里已经会自动找，不用加。` : '');
  };
  const remove = async (dir: string) => {
    setBusy(dir);
    try { await save(folders.map((f) => f.dir).filter((d) => d !== dir)); } catch (e) { setError((e as Error).message); } finally { setBusy(''); }
  };
  return (
    <Setting id="mv" icon={icon} title="MV 文件夹" state={folders.length ? `${folders.length} 个` : undefined} light={folders.some((f) => f.error === 'missing' || f.error === 'denied') ? 'warn' : folders.length ? 'ok' : 'off'}
      says="和歌放在一起的不用加"
      aside={shut.length > 0 && <p className="st-note">{shut.map((f) => `「${f.dir}」`).join('、')}读不到，里面的 MV 找不出来。{packaged
        ? '到飞牛「应用中心 → TrackFerry → 应用设置 → 授权目录」添加它，权限选只读。'
        : shut.some((f) => f.error === 'missing') ? '在 compose.yaml 的 volumes 里把音乐文件夹只读挂到这个路径，再执行 docker compose up -d。' : '在 NAS 上给它读取权限。'}</p>}>
      <div className="st-body fold-list">
        {folders.length > 0 && <ul role="list">{folders.map((f) => (
          <li key={f.dir}>
            <div><b>{last(f.dir)}</b><small className="mono">{f.dir}</small>
              {f.error === 'covered' ? <small>这里已经会自动找，可以移除</small> : f.error ? <small className="fold-bad">{f.error === 'missing' ? '现在找不到' : troubles[f.error] ?? f.error}</small> : <small className="num">{f.videos.toLocaleString('zh-CN')} 个视频</small>}</div>
            <button type="button" className="btn btn-small btn-quiet" disabled={!!busy} aria-label={`移除 ${last(f.dir)}`} onClick={() => void remove(f.dir)}>{busy === f.dir ? '正在移除…' : '移除'}</button>
          </li>
        ))}</ul>}
        <button type="button" className="btn fold-add" disabled={!data} onClick={() => { setNote(''); setAdding(true); }}>添加文件夹</button>
        {note && <p className="hint" role="status">{note}</p>}
        {error && <p className="field-error" role="alert">{error}</p>}
      </div>
      {adding && <FolderPick title="添加 MV 文件夹" packaged={packaged} onClose={() => setAdding(false)} add={async (dir) => { await save([...folders.map((f) => f.dir), dir]); setAdding(false); }} />}
    </Setting>
  );
}
