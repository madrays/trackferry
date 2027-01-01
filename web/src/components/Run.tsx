import { DiagnosisLink } from '../components/Diagnosis';
import { useEffect, useState } from 'react';
import { showDiagnosis, type TakeoverRun } from '../api';
import { landedAt, outcome, stepLabel } from '../route';
import { clock, secs } from '../copy';

export function RunSteps({ run }: { run: TakeoverRun }) {
  if (run.diagnosis) return <DiagnosisLink report={run.diagnosis} run={run} />;
  const landed = landedAt(run);
  const lead = run.upstream_ms ? run.started_ms - run.upstream_ms : 0;
  const [headline, ...tips] = (run.detail ?? '').split('\n').map((line) => line.trim()).filter(Boolean);
  const diagTone = run.outcome === 'failed' ? 'bad' : 'warn';
  return (
    <div className="runsteps">
      {landed !== undefined && (
        <p>开始接管 <b className="num">{secs(landed)} 秒</b>后放上{lead > 0 && <>，从小爱听清算起 <b className="num">{secs(lead + landed)} 秒</b></>}</p>
      )}
      {tips.length ? <div className={`run-diag run-diag-${diagTone}`}>
        <p className="run-diag-head">{headline}</p>
        <ul className="run-tips">{tips.map((tip, i) => <li key={i}>{tip}</li>)}</ul>
      </div> : headline && <p className="muted">{headline}</p>}
      <ol>
        {(run.steps ?? []).map((s, i) => (
          <li key={i} className={s.ok ? '' : 'bad'}>
            <span className="num">{secs(s.at_ms)}</span>
            <span>{stepLabel(s.step)}</span>
            <span className="muted">{s.detail}</span>
          </li>
        ))}
      </ol>
    </div>
  );
}

export function RunRow({ run, autoOpen }: { run: TakeoverRun; autoOpen?: boolean }) {
  const o = outcome(run);
  const shouldOpen = Boolean(autoOpen && (run.outcome === 'dispatched' || run.outcome === 'failed'));
  const [open, setOpen] = useState(shouldOpen);
  useEffect(() => {
    if (shouldOpen) setOpen(true);
  }, [shouldOpen, run.id]);
  if (run.diagnosis) return <li><button type="button" className="diag-row" onClick={() => showDiagnosis(run.diagnosis!, run)} aria-haspopup="dialog">
    <span className="num">{clock(run.started_ms)}</span><span>{run.source}</span>
    <span className={`tag tag-${o.tone}`}>{o.text} ›</span>
  </button></li>;
  return (
    <li>
      <details className="run" open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
        <summary>
          <span className="num">{clock(run.started_ms)}</span>
          <span>{run.device_name || run.device_id}</span>
          <span className="muted run-src">{run.source}</span>
          <span className={`tag tag-${o.tone}`}>{run.outcome === 'running' && <span className="spinner spinner-tiny" />}{o.text}</span>
        </summary>
        <RunSteps run={run} />
      </details>
    </li>
  );
}
