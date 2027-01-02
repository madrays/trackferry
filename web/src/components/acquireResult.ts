import type { AcquireTask } from '../api';

type TaskResult = Pick<AcquireTask, 'status' | 'result' | 'track_id' | 'saved_path' | 'message' | 'want_favorites' | 'want_playlists'>;

// 重试沿用原任务，旧的曲目编号可能还在。优先看这次明确的结果，再用编号和保存路径补足旧消息。
export function acquireOutcome(t: TaskResult) {
  const message = t.message?.trim() ?? '';
  if (t.status !== 'done' && t.status !== 'failed') return t.status;
  if (t.result === 'imported') return 'done';
  if (t.result === 'unsynced') return 'unsynced';
  if (t.result === 'failed') return 'downloadFailed';
  if (t.result === 'pending_scan') return t.status === 'failed' || message.includes('还没扫到') ? 'unindexed' : 'saved';
  if (t.status === 'failed' && message.startsWith('下载失败')) return 'downloadFailed';
  if (message.startsWith('已存好') || message.startsWith('已存进文件夹')) {
    return t.status === 'failed' || message.includes('还没扫到') ? 'unindexed' : 'saved';
  }
  if ((t.track_id ?? 0) > 0 || message.startsWith('已入库') || message.startsWith('曲库里已经有了')) {
    return t.status === 'failed' ? 'unsynced' : 'done';
  }
  if (t.status === 'done') return 'saved';
  if (t.saved_path?.trim()) return 'unindexed';
  return message ? 'downloadFailed' : 'failed';
}

export const acquireMeta: Record<ReturnType<typeof acquireOutcome>, { label: string; tone: string }> = {
  queued: { label: '排队中', tone: '' },
  downloading: { label: '转存中', tone: 'warn' },
  tagging: { label: '写标签', tone: 'warn' },
  scanning: { label: '等待入库', tone: 'warn' },
  done: { label: '已入库', tone: 'ok' },
  existed: { label: '曲库已有', tone: 'ok' },
  saved: { label: '待扫描', tone: 'warn' },
  unindexed: { label: '待扫描', tone: 'warn' },
  unsynced: { label: '已入库未同步', tone: 'warn' },
  downloadFailed: { label: '下载失败', tone: 'bad' },
  failed: { label: '未完成', tone: 'bad' },
};

// 旧任务即使只写一张歌单也会说“收藏和歌单”。只有原任务的目标能说明要补哪一项。
function syncReason(t: TaskResult, message: string, indexed: boolean) {
  const favorites = t.want_favorites?.length ?? 0;
  const playlists = t.want_playlists?.length ?? 0;
  const target = favorites && playlists ? '收藏和歌单' : favorites ? '收藏' : playlists ? '歌单' : '';
  const pending = indexed && favorites + playlists > 1 ? '未全部同步' : '未同步';
  if (!message && target) return (indexed ? '已入库' : '已存好') + '，' + target + pending;
  return message.replace(/(?:但)?收藏和歌单(?:有的)?没同步上?$/, target ? target + pending : '同步未完成');
}

export function acquireResult(t: TaskResult, retryHere = false) {
  const outcome = acquireOutcome(t);
  const meta = acquireMeta[outcome] ?? { label: t.status, tone: '' };
  let message = t.message?.trim() ?? '';
  let summary = '';
  if (outcome === 'saved') {
    const sync = message.includes('未同步') ? message.slice(message.lastIndexOf('，', message.indexOf('未同步')) + 1) : '';
    message = '已存到服务器，扫描后才会入库' + (sync ? '。' + sync : '');
  }
  if (outcome === 'unindexed' || outcome === 'unsynced') {
    const indexed = outcome === 'unsynced';
    const reason = message.split('。请先')[0].replace(/；点重试再同步$/, '');
    summary = indexed ? '先查写入权限' : '先查扫描范围';
    const check = indexed ? '确认目标曲库有这首歌，并检查写入权限' : '确认转存目录在目标曲库的扫描范围内';
    message = (syncReason(t, reason, indexed) || meta.label) + '。请先' + check;
    if (t.status === 'failed') {
      const where = retryHere ? '' : '在网页「设置 → 找歌 → 转存到曲库」打开原任务，';
      message += (indexed ? '。' : '。入库后，') + where + '点「重试这首」';
    }
  }
  if (outcome === 'unsynced') message = message.replace(/^已入库，歌单未同步/, '歌已入库，歌单未同步');
  const reason = outcome === 'downloadFailed' ? message.replace(/^(下载失败|未完成)[。，：:！!\s]*/, '') : '';
  return { ...meta, outcome, message, summary, reason };
}
