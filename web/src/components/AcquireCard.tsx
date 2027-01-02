import { useState } from 'react';
import { api, ApiError, type AcquireLayout, type AcquireOverview, type AcquireSettings } from '../api';
import { AcquireQueue, acquireChanged, isTaskActive, useAcquire } from './Acquire';
import { Pick } from './Pick';
import { Setting, type Light } from './Setting';
import { size } from './Storage';
import { SourceIcon } from './SourceIcon';
import './acquire.css';

const layouts: { value: AcquireLayout; label: string; sample: string }[] = [
  { value: 'flat', label: '歌手 - 歌名', sample: '周杰伦 - 晴天.flac' },
  { value: 'title_first', label: '歌名 - 歌手', sample: '晴天 - 周杰伦.flac' },
  { value: 'artist_dir', label: '歌手 / 歌手 - 歌名', sample: '周杰伦/周杰伦 - 晴天.flac' },
  { value: 'nested', label: '歌手 / 专辑 / 歌手 - 歌名', sample: '周杰伦/叶惠美/周杰伦 - 晴天.flac' },
  { value: 'track_nested', label: '歌手 / 专辑 / 曲号 - 歌名', sample: '周杰伦/叶惠美/03 - 晴天.flac' },
];

function Toggle({ on, busy, onChange, title }: { on: boolean; busy: boolean; onChange: (v: boolean) => void; title: string }) {
  return (
    <label className="acq-opt">
      <span><b>{title}</b></span>
      <span className="switch"><input type="checkbox" role="switch" checked={on} disabled={busy} onChange={(e) => onChange(e.target.checked)} aria-label={title} /><span /></span>
    </label>
  );
}

/** 两三个选项里挑一个，选项旁边写清楚会怎样。 */
function Choose<T extends string>({ value, busy, onPick, label, choices }: { value: T; busy: boolean; onPick: (v: T) => void; label: string; choices: { value: T; label: string }[] }) {
  return (
    <div className="segmented acq-seg" role="radiogroup" aria-label={label}>
      {choices.map((c) => (
        <button key={c.value} type="button" role="radio" aria-checked={value === c.value} className={`seg ${value === c.value ? 'on' : ''}`} disabled={busy} onClick={() => onPick(c.value)}>{c.label}</button>
      ))}
    </div>
  );
}

/**
 * 转存：把 Subsonic 服务器上找到的歌存进曲库目录，写好标签、封面和歌词，
 * 再通知曲库服务器扫描；收藏和曲库歌单里的在线歌在入库后写回服务器。
 */
export function AcquireCard() {
  const { overview, setOverview } = useAcquire(true);
  const [busy, setBusy] = useState(false);
  const [acting, setActing] = useState<'' | 'scan' | 'retry'>('');
  const [err, setErr] = useState<string | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const [subdir, setSubdir] = useState<string | null>(null);

  const status = overview?.status;
  const light: Light = !status ? 'off' : status.ready ? 'ok' : status.mounted && !status.writable ? 'bad' : status.mounted ? 'warn' : 'off';

  if (!overview || !status) {
    return <Setting id="acquire" title="转存到曲库" />;
  }
  const { settings, tasks } = overview;
  const failed = tasks.filter((t) => t.status === 'failed').length;
  const active = tasks.filter(isTaskActive).length;

  const update = async (patch: Partial<AcquireSettings>) => {
    if (busy) return;
    setBusy(true);
    setErr(null);
    const was = settings;
    const next: AcquireSettings = { ...settings, ...patch };
    setOverview((cur: AcquireOverview | null) => cur && { ...cur, settings: next });
    try {
      setOverview(await api.saveAcquireSettings(next));
    } catch (e) {
      setOverview((cur: AcquireOverview | null) => cur && { ...cur, settings: was });
      setErr((e as ApiError).message);
    } finally {
      setBusy(false);
    }
  };
  const saveSubdir = () => {
    if (subdir === null) return;
    const v = subdir.trim();
    setSubdir(null);
    if (v !== settings.subdir) void update({ subdir: v });
  };
  const scan = async () => {
    setActing('scan');
    setErr(null);
    setNote(null);
    try {
      const r = await api.scanAcquire();
      setOverview(r.overview);
      setNote('已通知曲库服务器扫描，完成后可在曲库中查看结果');
    } catch (e) {
      setErr((e as ApiError).message);
    } finally {
      setActing('');
    }
  };
  const retry = async (id = '') => {
    setActing('retry');
    setErr(null);
    setNote(null);
    try {
      const r = await api.retryAcquire(id);
      setOverview(r.overview);
      acquireChanged();
    } catch (e) {
      setErr((e as ApiError).message);
    } finally {
      setActing('');
    }
  };
  const clear = async () => {
    try { setOverview((await api.clearAcquireTasks()).overview); } catch (e) { setErr((e as ApiError).message); }
  };

  const state = status.ready ? (active ? `${active} 首处理中` : '可用') : !status.place ? '没选位置' : !status.mounted ? '没挂载' : !status.writable ? '写不进去' : '没有可用服务器';
  const sample = (layouts.find((l) => l.value === settings.layout)?.sample ?? '').replace(/\.flac$/, settings.prefer_quality === 'high' ? '.mp3' : '.flac');
  const shownDir = subdir ?? settings.subdir;

  return (
    <Setting id="acquire" title="转存到曲库" light={light} state={state}
      actions={status.ready ? <button className="btn" disabled={!!acting} onClick={() => void scan()}>{acting === 'scan' ? <><span className="spinner spinner-tiny" />通知中</> : '扫描曲库'}</button> : undefined}>

      {err && <p className="field-error" role="alert">{err}</p>}
      {note && <p className="acq-note" role="status">{note}</p>}
      {failed > 0 && (
        <div className="acq-retry">
          <span>{failed} 首待处理</span>
          <button className="btn btn-small" disabled={!!acting} onClick={() => void retry()}>{acting === 'retry' ? <><span className="spinner spinner-tiny" />重试中</> : '全部重试'}</button>
        </div>
      )}
      <AcquireQueue tasks={tasks} batches={overview.batches} onClear={() => void clear()} onRetry={(id) => void retry(id)} />
      <section className="acq-group" aria-labelledby="acq-g0">
        <h3 id="acq-g0">存到哪里</h3>
        <div className="acq-places" role="radiogroup" aria-labelledby="acq-g0">
          {(status.places ?? []).map((p) => {
            const on = status.place === p.id;
            const tag = !p.writable ? '写不进去' : on ? '正在用' : '可以用';
            return (
              <button key={p.id} type="button" role="radio" aria-checked={on} title={p.says} className={`acq-place ${on ? 'on' : ''} ${p.mounted && p.writable ? '' : 'dim'}`}
                disabled={busy || !p.mounted} onClick={() => { if (!on) void update({ place: p.id }); }}>
                <span className="acq-place-head"><b>{p.label}</b><em className={`tag ${!p.writable ? 'tag-bad' : on ? 'tag-ok' : ''}`}>{tag}</em></span>
                <span className="mono">{p.root}</span>
                {p.free_bytes ? <small className="num acq-place-free">可用 {size(p.free_bytes)}</small> : null}
              </button>
            );
          })}
        </div>
      </section>

      <div className="acq-status">
        <div className="acq-stat">
          <small>从这里转存</small>
          {status.from?.length ? (
            <span className="acq-targets">{status.from.map((f) => <span key={f.source} className="acq-target" title={f.name}><SourceIcon name={f.source} brand={f.type} />{f.name}</span>)}</span>
          ) : <span className="muted">还没有打开的音乐服务器</span>}
        </div>
        <div className="acq-stat">
          <small>已存入</small>
          <b className="num">{status.downloaded_files.toLocaleString('zh-CN')} 首</b>
          <span className="muted num">{size(status.downloaded_bytes)}</span>
        </div>
        <div className="acq-stat">
          <small>已启用的曲库</small>
          {status.targets?.length ? (
            <span className="acq-targets">{status.targets.map((t) => <span key={t.kind} className="acq-target" title={t.name}><SourceIcon name={t.kind === 'files' ? 'library' : t.kind} />{t.name}</span>)}</span>
          ) : <span className="muted">没有开着的曲库</span>}
        </div>
      </div>

      {!status.ready && status.error && <p className="acq-hint">{status.error}</p>}

      <section className="acq-group" aria-labelledby="acq-g1">
        <h3 id="acq-g1">什么时候转存</h3>
        <Toggle on={settings.auto_favorite} busy={busy} onChange={(v) => void update({ auto_favorite: v })}
          title="收藏在线歌时转存" />
        <Toggle on={settings.auto_playlist} busy={busy} onChange={(v) => void update({ auto_playlist: v })}
          title="加入曲库歌单时转存" />
        <Toggle on={settings.auto_scan} busy={busy} onChange={(v) => void update({ auto_scan: v })}
          title="存好后通知曲库扫描" />
      </section>

      <section className="acq-group" aria-labelledby="acq-g2">
        <h3 id="acq-g2">存成什么样</h3>
        <div className="acq-row">
          <span><b>转存音质</b></span>
          <Choose value={settings.prefer_quality} busy={busy} label="音质" onPick={(v) => void update({ prefer_quality: v })}
            choices={[{ value: 'lossless', label: '无损优先' }, { value: 'high', label: '320k MP3' }]} />
        </div>
        <div className="acq-row">
          <span><b>单曲已在曲库时</b></span>
          <Choose value={settings.duplicate_policy} busy={busy} label="曲库里已经有" onPick={(v) => void update({ duplicate_policy: v })}
            choices={[{ value: 'skip', label: '跳过' }, { value: 'upgrade', label: '升级无损' }]} />
        </div>
        <div className="acq-row">
          <span><b>文件名和文件夹</b><small className="mono">{[shownDir, sample].filter(Boolean).join('/')}</small></span>
          <Pick value={settings.layout} label="文件名和文件夹" choices={layouts} onPick={(v) => void update({ layout: v })} />
        </div>
        <label className="acq-row acq-subdir">
          <span><b>子文件夹</b></span>
          <input value={shownDir} placeholder="可选，最多三层" maxLength={120} disabled={busy} spellCheck={false} autoCapitalize="off"
            onChange={(e) => setSubdir(e.target.value)} onBlur={saveSubdir} onKeyDown={(e) => { if (e.key === 'Enter') (e.target as HTMLInputElement).blur(); }} />
        </label>
      </section>

      <section className="acq-group" aria-labelledby="acq-g3">
        <h3 id="acq-g3">一起写进去</h3>
        <Toggle on={settings.embed_tags} busy={busy} onChange={(v) => void update({ embed_tags: v })}
          title="写入歌曲标签" />
        <Toggle on={settings.embed_cover} busy={busy} onChange={(v) => void update({ embed_cover: v })}
          title="内嵌封面" />
        <Toggle on={settings.save_album_cover} busy={busy} onChange={(v) => void update({ save_album_cover: v })}
          title="专辑文件夹放 cover.jpg" />
        <Toggle on={settings.embed_lyrics} busy={busy} onChange={(v) => void update({ embed_lyrics: v })}
          title="内嵌歌词" />
        <Toggle on={settings.lrc} busy={busy} onChange={(v) => void update({ lrc: v })}
          title="保存同名歌词文件" />
      </section>
    </Setting>
  );
}
