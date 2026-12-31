import { api, ApiError, type SpeakerSleepTimer } from './api.ts';
import { experienceVersion, remoteEnabled } from './experience.ts';

export interface TimerView {
  timer?: SpeakerSleepTimer;
  due?: number; // 浏览器单调时钟上的截止点，只供显示和回读。
  writing?: boolean;
  conflict?: boolean;
  error?: string;
}

const pollMs = 12_000;
// 切换音箱或重新打开弹层时仍是同一服务端，换登录身份后重新判断。
let confirmedOwner: number | undefined;

function problem(error: unknown, mayBeLegacy: boolean) {
  if (!(error instanceof ApiError)) return '暂时读不到音箱定时，请重新读取。';
  if (error.code === 'no_device') return '找不到这台音箱，请重新选择播放设备。';
  if (error.code === 'device_off') return '这台音箱还没有接管。';
  if (error.code === 'local_only') return '纯听模式下无法管理音箱定时。';
  if (error.status === 403) return '当前账号没有这台音箱的控制权限。';
  if (mayBeLegacy && error.status === 404 && error.code === 'not_found') return '未找到音箱定时接口，请确认 TrackFerry 服务端已升级。';
  if (error.status === 404 || error.status === 405) return '暂时读不到音箱定时，请重新读取。';
  return error.message || '暂时读不到音箱定时，请重新读取。';
}

/** 只观察当前输出。切换、关页时丢弃旧请求，服务端的计划继续执行。 */
export function watchSleepTimer(id: string, show: (view: TimerView) => void, now = () => performance.now()) {
  const owner = experienceVersion();
  let view: TimerView = {};
  let request: AbortController | undefined;
  let next: ReturnType<typeof setTimeout> | undefined;
  let checkedDeadline: string | undefined;
  let closed = false;
  const current = () => !closed && owner === experienceVersion() && remoteEnabled();
  const update = (value: TimerView) => { view = value; show(value); };

  async function sync(change?: { minutes: number; revision: string }): Promise<void> {
    if (!current() || view.writing || (request && !change)) return;
    clearTimeout(next);
    request?.abort();
    const job = new AbortController();
    request = job;
    const timeout = setTimeout(() => job.abort(), 10_000);
    const start = now();
    if (change) update({ timer: view.timer, due: view.due, writing: true });
    else if (view.error) update({ conflict: view.conflict });
    try {
      const timer = change
        ? await api.setSpeakerSleepTimer(id, change.minutes, change.revision, job.signal)
        : await api.speakerSleepTimer(id, job.signal);
      if (!current() || request !== job) return;
      if (job.signal.aborted) throw new Error();
      confirmedOwner = owner;
      if (change && timer.state === 'failed') {
        update({ error: timer.message ? '定时操作失败，' + timer.message : '定时操作失败，请重新读取。' });
        next = setTimeout(refresh, pollMs);
        return;
      }
      if (change && (change.minutes
        ? timer.state !== 'active' || timer.revision === change.revision
        : timer.state !== 'idle'))
        throw new ApiError(502, 'bad_answer', '服务端未确认操作，请重新读取。');
      const end = now();
      const due = timer.state === 'active' ? (start + end) / 2 + timer.deadline_ms - timer.server_now_ms : undefined;
      update({ timer, due, conflict: view.conflict });
      // 同一时刻只留一次回读。若到点仍在执行，恢复常规同步，避免连续请求。
      const atDeadline = due !== undefined && due > end && due - end < pollMs && checkedDeadline !== timer.revision;
      next = setTimeout(() => {
        if (atDeadline) checkedDeadline = timer.revision;
        void refresh();
      }, atDeadline ? Math.ceil(due - end) : pollMs);
    } catch (error) {
      if (!current() || request !== job) return;
      if (change && error instanceof ApiError && error.status === 409 && error.code === 'revision_conflict') {
        request = undefined;
        update({ conflict: true });
        return sync();
      }
      const unconfirmed = change && (!(error instanceof ApiError) || !error.status || error.status >= 500 ||
        (error.status === 404 && error.code !== 'no_device') || error.status === 405);
      const message = unconfirmed ? '未确认定时是否已更改，请重新读取后再操作。' : problem(error, !change && confirmedOwner !== owner);
      update({ conflict: view.conflict, error: message });
      const transient = error instanceof ApiError && (error.status === 0 || (error.status >= 500 && error.code !== 'bad_answer'));
      if (unconfirmed || job.signal.aborted || transient) next = setTimeout(refresh, pollMs);
    } finally {
      clearTimeout(timeout);
      if (request === job) request = undefined;
    }
  }

  function refresh() {
    if (!document.hidden) return sync();
  }
  function save(minutes: number, revision: string) {
    const { timer, due } = view;
    if (!timer || timer.revision !== revision || timer.state === 'stopping' || (due !== undefined && due <= now())) return;
    return sync({ minutes, revision });
  }
  function close() {
    closed = true;
    clearTimeout(next);
    request?.abort();
  }
  return { refresh, save, close };
}
