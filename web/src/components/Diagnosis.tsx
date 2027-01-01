import { useEffect, useState } from 'react';
import { api, showDiagnosis, type Diagnosis, type TakeoverRun } from '../api';
import { Sheet } from './Sheet';
import './diagnosis.css';

type Case = { report: Diagnosis; run?: TakeoverRun };
type Actions = { go: (action: string) => void; refresh: () => Promise<void> };

export function DiagnosisLink({ report, run }: Partial<Case>) {
  return report && <button type="button" className="link diag-link" aria-haspopup="dialog" onClick={() => showDiagnosis(report, run)}>查看诊断 · {report.code} ›</button>;
}

// Keep the open snapshot while the list refreshes or a comparison starts a new run.
export function DiagnosisHost(props: Actions) {
  const [current, set] = useState<Case>();
  useEffect(() => {
    const open = (event: Event) => set((event as CustomEvent<Case>).detail);
    window.addEventListener('trackferry:diagnosis', open);
    return () => window.removeEventListener('trackferry:diagnosis', open);
  }, []);
  return current && <Panel key={current.report.copy} {...props} {...current} close={() => set(undefined)} />;
}

function Panel({ report, run, refresh, go, close }: Case & Actions & { close: () => void }) {
  const [d, set] = useState(report);
  const [busy, wait] = useState(false);
  const [note, say] = useState('');
  const [manual, select] = useState(false);
  const act = async (action: string) => {
    wait(true);
    say('');
    try {
      if (action === 'scan') say((await api.scanLibrary()).started ? '已开始同步，完成后查看本轮明细。' : '曲库正在同步。');
      else if (action === 'cast') { await api.castScan(); say('已开始搜索，请查看投屏列表。'); }
      else if (run && ['probe', 'tone', 'mp3'].includes(action)) {
        set(await api.recheck(run, action));
        if (action === 'mp3') await refresh();
      } else if (['search', 'speakers', 'xiaomi', 'address'].includes(action)) { close(); go(action); }
    } catch (err) { say((err as Error).message); }
    finally { wait(false); }
  };
  const copy = async () => {
    try { await navigator.clipboard.writeText(d.copy); say('已复制脱敏现场'); }
    catch { select(true); }
  };
  return <Sheet title={`诊断现场 · ${d.code}`} onClose={close} className="diag">
    {[d.check, d].map((item, i) => item && <section className="diag-report" key={i}>
      {d.check && <b>{i ? '原记录' : '复测'} · {item.code}</b>}
      <h3>{item.reason}</h3>
      <p>{item.advice}</p>
      {item === (d.check ?? d) && <>
        <div className="diag-actions">
          {item.action && (i || !['mp3', 'tone', 'probe'].includes(item.action)) && <button type="button" className="btn btn-small btn-primary" disabled={busy} onClick={() => act(item.action!)}>{busy ? '正在验证…' : item.button}</button>}
          <button className="btn btn-small" type="button" onClick={copy}>复制诊断信息</button>
        </div>
        {note && <p role="status">{note}</p>}
        {manual && <textarea aria-label="手动复制诊断信息" readOnly value={d.copy} ref={(el) => el?.select()} />}
      </>}
      <div className="diag-proof"><b>判断依据</b> {item.evidence}</div>
      <dl>{item.fields.map(([k, v]) => <div key={k} className={k === item.related ? 'related' : ''}><dt>{k}</dt><dd>{v}</dd></div>)}</dl>
      {item.timeline && <><h4>时间线 · 与上一步的间隔</h4>
        {item.timeline.map((line, n) => {
          const [time, delta, ...what] = line.split(' ');
          return <div className={time.includes('–') ? 'diag-step span-time' : 'diag-step'} key={n}><time>{time}</time><span>{delta}</span><div>{what.join(' ')}</div></div>;
        })}
      </>}
    </section>)}
  </Sheet>;
}
