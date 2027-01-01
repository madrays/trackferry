import { useEffect, useState } from 'react';
import { api } from '../api';
import { clock, day } from '../copy';
import { Pick } from './Pick';
import { goToSetting, Setting, WavesIcon } from './Setting';

/** 各来源、文件夹视图共用刷新通知。 */
export const SOURCES_CHANGED = 'tf-sources';
export const sourcesChanged = () => window.dispatchEvent(new Event(SOURCES_CHANGED));

const interval = (m = 360) => !m ? '关' : m < 60 ? `每 ${m} 分钟` : `每 ${m / 60} 小时`;

export function SyncLink({ minutes, folder }: { minutes?: number; folder?: boolean }) {
  return <button type="button" className="link" onClick={() => goToSetting('sync')}>
    {folder ? '自动扫描' : '自动同步'} · {interval(minutes)} ›
  </button>;
}

/** 所有来源共用同一周期和扫描任务，复用文件夹已有的定时刷新。 */
export function LibrarySync({ data }: { data?: Awaited<ReturnType<typeof api.library>> }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [pending, setPending] = useState<number>();
  useEffect(() => { setPending(undefined); }, [data]);
  const run = async (minutes?: number) => {
    setBusy(true);
    setError('');
    setPending(minutes);
    try {
      if (minutes === undefined) await api.scanLibrary();
      else await api.setEvery(minutes);
      sourcesChanged();
    } catch (e) {
      setError((e as Error).message);
      setPending(undefined);
    } finally { setBusy(false); }
  };
  const lib = data?.library, last = lib?.last;
  const minutes = pending ?? data?.every_minutes ?? 360;
  const folderOnly = data?.use?.order.length === 1 && data.use.folder;
  const choices = [5, 15, 30, 60, 180, 360, 720, 1440, 0]
    .filter((m) => !folderOnly || m !== 5 || minutes === 5).map((value) => ({ value, label: interval(value) }));
  return <Setting id="sync" icon={<WavesIcon />} title="同步与扫描" light={last?.error ? 'warn' : 'off'}
    state={lib?.running ? '正在同步' : data ? interval(minutes) : undefined}
    says={last?.finished_ms ? `${day(last.finished_ms)} ${clock(last.finished_ms).slice(0, 5)} · 共 ${lib?.tracks} 首` : '所有曲库来源和音乐文件夹共用一个周期'}>
    {data && <div className="kept" inert={busy}><div><b>自动同步</b><small>同时扫描音乐文件夹</small></div>
      <Pick label="自动同步" value={minutes} choices={choices} onPick={run} /></div>}
    {!!data?.use?.order.length && <button className="btn" disabled={busy || lib?.running} onClick={() => void run()}>
      {folderOnly ? '立即扫描' : '立即同步'}
    </button>}
    {(error || last?.error) && <p className="field-error" role="alert">{error || last?.error}</p>}
  </Setting>;
}
