import { useEffect, useRef, useState } from 'react';
import type { Device } from '../api';
import { deviceTitle, length } from '../copy';
import { useLive } from '../live';
import { sleepIcon } from '../local-player/PlayerTools';
import { watchSleepTimer, type TimerView } from '../sleepTimer';
import { SettingLink } from './Setting';
import { Sheet } from './Sheet';

export function SpeakerSleepButton({ device, row }: { device: Device; row?: boolean }) {
  const [open, setOpen] = useState(false);
  const [view, setView] = useState<TimerView>({});
  const watch = useRef<ReturnType<typeof watchSleepTimer>>(null);
  const online = useLive().on;
  const { timer, due, writing, conflict, error } = view;
  const name = deviceTitle(device);

  useEffect(() => {
    const current = watchSleepTimer(device.device_id, setView);
    watch.current = current;
    const refresh = () => void current.refresh();
    refresh();
    document.addEventListener('visibilitychange', refresh);
    window.addEventListener('online', refresh);
    window.addEventListener('pageshow', refresh);
    return () => {
      watch.current = null;
      current.close();
      document.removeEventListener('visibilitychange', refresh);
      window.removeEventListener('online', refresh);
      window.removeEventListener('pageshow', refresh);
    };
  }, [device.device_id]);
  useEffect(() => { if (online) void watch.current?.refresh(); }, [online]);

  const [, tick] = useState(0);
  useEffect(() => {
    if (!open || due === undefined) return;
    const interval = setInterval(() => {
      if (!document.hidden) tick((n) => n + 1);
    }, 1000);
    return () => clearInterval(interval);
  }, [open, due]);
  const remaining = due === undefined ? 0 : Math.max(0, Math.ceil((due - performance.now()) / 1000));
  const active = timer?.state === 'active';
  const stopping = timer?.state === 'stopping';
  const failed = timer?.state === 'failed';
  const pending = stopping || (active && !remaining);
  const label = pending ? '，正在确认停止结果' : active ? '，服务端计时中' : failed ? '，停止失败' : '';
  const show = () => { setOpen(true); void watch.current?.refresh(); };
  return <>
    {row ? <SettingLink id="timer" title="睡眠定时" says={name} state={label.slice(1) || (timer && '未设置')} dialog action={show} />
      : <button type="button" className="foot-btn speaker-sleep" data-spec="speaker.sleep-timer.open" data-state={timer?.state}
          aria-label={`睡眠定时，${name}${label}`} title={`睡眠定时${label}`} aria-haspopup="dialog" aria-expanded={open}
          onClick={show}>{sleepIcon}</button>}
    {open && <Sheet title="睡眠定时" onClose={() => setOpen(false)} className="speaker-sleep-sheet">
      <p><b>{name}</b><br />{timer && <span className="muted">设置后由 TrackFerry 服务端计时，关掉网页也有效。</span>}</p>
      {conflict && <p role="alert">定时已变更或正在执行。请核对最新状态后再操作。</p>}
      {error ? <p className="field-error" role="alert">{error}</p> : <p role="status" className={failed ? 'field-error' : undefined}>
        {writing ? '正在提交…' : !timer ? '正在读取定时…' : failed ? `定时停止失败${timer.message ? '，' + timer.message : ''}`
          : stopping ? '正在停止播放…' : pending ? '时间已到，正在确认结果…' : active ? '还剩 ' : '未设置定时'}
        {!writing && remaining > 0 && <strong className="num" role="timer" aria-live="off">{length(remaining * 1000)}</strong>}
      </p>}
      <div className="picks">
        {error && <button type="button" onClick={() => void watch.current?.refresh()}><b>重新读取</b></button>}
        {timer && !pending && <>
          {[15, 30, 45, 60].map((minutes) => <button key={minutes} type="button" disabled={writing}
            onClick={() => void watch.current?.save(minutes, timer.revision)}><b>{active && '改为 '}{minutes} 分钟后停止</b></button>)}
          {active && <button type="button" disabled={writing} className="pick-danger"
            onClick={() => void watch.current?.save(0, timer.revision)}><b>取消定时</b></button>}
        </>}
      </div>
    </Sheet>}
  </>;
}
