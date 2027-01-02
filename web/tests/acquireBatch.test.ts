import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { AcquireTask } from '../src/api';
import { groupTasks, planAcquire, legacyProgress, submitLegacy } from '../src/components/acquireBatch.ts';
import { acquireResult } from '../src/components/acquireResult.ts';

const task = (id: string, fields: Partial<AcquireTask> = {}): AcquireTask =>
  ({ id, title: id, artist: '', status: 'queued', updated_ms: 1, ...fields });

test('整份按键或歌名与歌手排除重复和在途任务，保留版本，按名查找不提交合成键', () => {
  const result = planAcquire([
    { title: '湖', state: 'library' }, { title: '河', key: 'a:1' }, { title: '河！', key: 'b:2' },
    { title: '河 (Live)', by_name: true, key: 'by-name', artist: '舟' }, { title: '海', key: 'c:3' },
    { title: '岸', key: 'c:4' }, { title: '风', state: 'missing' }, { title: '浪', why: '暂时受限' },
    { title: '山', ref: 'lib:fn:cut:demo', state: 'missing' }, { title: '潮' }, { title: '泉' },
  ], [task('雨', { key: 'c:3' }), task('岸', { key: 'other' }), task('潮', { result: 'pending_scan', status: 'done' }),
    task('泉', { status: 'failed', saved_path: 'example.flac' })]);
  assert.deepEqual(result.songs.map((s) => [s.title, s.key]), [['河', 'a:1'], ['河 (Live)', undefined], ['风', undefined]]);
  assert.deepEqual([result.existing, result.duplicates, result.already_queued, result.skipped, result.retained], [1, 1, 2, 2, 2]);
});

test('旧服按数量和字节分包，漏回执时只确认前面的整包，停止后续提交', async () => {
  const rows = Array.from({ length: 517 }, (_, i) => ({ title: String(i) }));
  const lengths: number[] = [];
  const result = await submitLegacy(rows, async (chunk) => {
    lengths.push(chunk.length);
    return chunk.map((s) => task(s.title));
  });
  assert.deepEqual(lengths, [...Array(10).fill(50), 17]);
  assert.equal(result.tasks.length, 517);
  let sent = 0;
  const partial = await submitLegacy(rows, async (chunk) => {
    sent += chunk.length;
    return (sent === 100 ? chunk.slice(1) : chunk).map((s) => task(s.title));
  });
  assert.equal(sent, 100);
  assert.equal(partial.tasks.length, 50);
  assert.ok(partial.error);
  let requests = 0;
  const long = await submitLegacy(rows.slice(0, 4).map((r) => ({ ...r, album: '风'.repeat(60000) })), async (chunk) => {
    requests++;
    assert.ok(Buffer.byteLength(JSON.stringify({ songs: chunk })) <= 512 * 1024);
    return chunk.map((s) => task(s.title));
  });
  assert.equal(requests, 2);
  assert.equal(long.tasks.length, 4);
});

test('结果字段优先于旧消息和编号，旧服丢失的活动任务不算完成', () => {
  const replies = [task('a', { status: 'done', track_id: 1, result: 'pending_scan' }),
    task('b', { status: 'failed', result: 'unsynced' }), task('c', { status: 'failed', result: 'failed', track_id: 3 }),
    task('d'), task('e')];
  const b = legacyProgress(replies, [task('d', { status: 'done', result: 'imported' })]);
  assert.deepEqual(b.tasks.map((t) => acquireResult(t).outcome), ['saved', 'unsynced', 'downloadFailed', 'done']);
  assert.deepEqual([b.imported, b.pending_scan, b.failed, b.unsynced, b.missing, b.finished], [1, 1, 1, 1, 1, false]);
});

test('队列按歌曲入库阶段分组，回写失败与尚未扫到的歌仍可重试', () => {
  const tasks = [
    task('a', { status: 'failed', result: 'unsynced' }),
    task('b', { status: 'done', result: 'imported' }),
    task('c', { status: 'done', result: 'pending_scan' }),
    task('d', { status: 'failed', result: 'pending_scan', track_id: 6 }),
    task('e', { status: 'failed', result: 'failed', message: '下载失败。没有匹配项' }),
    task('f', { status: 'scanning' }),
    task('g', { status: 'existed' }),
    task('h', { status: 'failed', track_id: 1 }),
    task('i', { status: 'failed', saved_path: 'demo.flac' }),
  ];
  const groups = groupTasks(tasks);
  const ids = (items: AcquireTask[]) => items.map((t) => t.id);
  assert.deepEqual(ids(groups.imported), ['a', 'b', 'g', 'h']);
  assert.deepEqual(ids(groups.pending_scan), ['c', 'd', 'i']);
  assert.deepEqual(ids(groups.failed), ['e']);
  assert.deepEqual(ids(groups.active), ['f']);
  assert.deepEqual(tasks.map((t) => acquireResult(t).reason).filter(Boolean), ['没有匹配项']);
  assert.equal(acquireResult({ status: 'failed', message: '下载失败。' }).reason, '');
});
