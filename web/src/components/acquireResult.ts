import type { AcquireTask, WriteTarget } from '../api';

type TaskResult = Pick<AcquireTask, 'status' | 'track_id' | 'saved_path' | 'message'>;

// 重试沿用原任务，旧的曲目编号可能还在。优先看这次明确的结果，再用编号和保存路径补足旧消息。
function acquireOutcome(t: TaskResult) {
  const message = t.message?.trim() ?? '';
  if (t.status !== 'done' && t.status !== 'failed') return t.status;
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
  saved: { label: '已保存', tone: 'ok' },
  unindexed: { label: '已存未入库', tone: 'warn' },
  unsynced: { label: '已入库未同步', tone: 'warn' },
  downloadFailed: { label: '下载失败', tone: 'bad' },
  failed: { label: '未完成', tone: 'bad' },
};

export function acquireResult(t: TaskResult) {
  const outcome = acquireOutcome(t);
  const meta = acquireMeta[outcome] ?? { label: t.status, tone: '' };
  let message = t.message?.trim() ?? '';
  // 旧服务端有些任务只说“点重试”，补上应先检查的内容。
  if ((outcome === 'unindexed' || outcome === 'unsynced') && !message.includes('扫描范围')) {
    const reason = message.replace(/；点重试再同步$/, '') || meta.label;
    const check = outcome === 'unindexed' ? '确认转存目录在目标曲库的扫描范围内' : '核对目标曲库的扫描范围和写入权限';
    message = reason + '。请先' + check + (t.status === 'failed' ? '，再重试' : '');
  }
  return { ...meta, outcome, message };
}

/** 自动扫描关闭时，已写入的歌与排队转存的歌分开说。多处写入不能把同一首歌重复计数。 */
export function manualPlaylistMessage(name: string, targets: WriteTarget[]) {
  const one = targets.length === 1 ? targets[0] : undefined;
  const results = [
    one?.added ? `新增 ${one.added} 首` : targets.some((t) => t.status === 'changed') ? '部分已加入' : '',
    one?.unchanged ? `${one.unchanged} 首已在歌单中` : '',
    one?.queued ? `${one.queued} 首已排队转存` : '已排队转存',
  ];
  return results.filter(Boolean).join('，') + `。自动扫描已关闭，转存的歌请在曲库扫到后手动加入「${name}」`;
}
