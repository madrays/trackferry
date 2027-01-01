import assert from 'node:assert/strict';
import { test } from 'node:test';
import { playlistResults } from '../src/batchSelection.ts';
import { acquireResult } from '../src/components/acquireResult.ts';

test('转存失败按保存、入库的实际结果说明原因，重试前先核对扫描范围', () => {
  const failed = { status: 'failed' } as const;
  const download = acquireResult({ ...failed, message: '下载到一半断了' });
  const saved = acquireResult({ ...failed, saved_path: 'demo.flac' });
  const indexed = acquireResult({ ...failed, track_id: 7, saved_path: 'demo.flac' });
  assert.equal(download.outcome, 'downloadFailed');
  assert.doesNotMatch(download.message, /扫描范围/);
  const fresh = acquireResult({ ...failed, track_id: 7, saved_path: 'demo.flac', message: '下载失败，文件不完整' });
  assert.equal(fresh.outcome, 'downloadFailed');
  assert.doesNotMatch(fresh.message, /扫描范围|写入权限|原任务/);
  assert.equal(saved.outcome, 'unindexed');
  assert.match(saved.summary, /扫描范围/);
  assert.match(saved.message, /转存目录.*目标曲库.*扫描范围.*入库后.*网页.*设置.*转存.*原任务.*重试这首/);
  assert.doesNotMatch(saved.message, /写入权限/);
  assert.equal(indexed.outcome, 'unsynced');
  assert.match(indexed.summary, /写入权限/);
  assert.match(indexed.message, /写入权限.*原任务.*重试这首/);
  assert.doesNotMatch(indexed.message, /入库后|扫描范围/);
  assert.equal(acquireResult(failed).outcome, 'failed');
});

test('旧版把两种目标合写时，只提示原任务实际请求的目标', () => {
  for (const message of [
    '已存好，曲库还没扫到，收藏和歌单没同步；点重试再同步',
    '已入库，收藏和歌单有的没同步上；点重试再同步',
    '曲库里已经有了，但收藏和歌单没同步上',
  ]) {
    const task = { status: 'failed', message } as const;
    const unknown = acquireResult(task);
    assert.equal(unknown.outcome, message.startsWith('已存好') ? 'unindexed' : 'unsynced');
    assert.match(unknown.message, /同步.*原任务.*重试/);
    assert.doesNotMatch(unknown.message, /收藏|歌单|点重试再同步/);
    const list = acquireResult({ ...task, want_playlists: ['demo~list'] });
    assert.match(list.message, /歌单未同步/);
    assert.doesNotMatch(list.message, /收藏/);
    const favorite = acquireResult({ ...task, want_favorites: ['demo'] });
    assert.match(favorite.message, /收藏未同步/);
    assert.doesNotMatch(favorite.message, /歌单/);
  }
  const both = acquireResult({ status: 'failed', message: '已入库，收藏和歌单有的没同步上；点重试再同步',
    want_favorites: ['demo'], want_playlists: ['demo~list'] });
  assert.match(both.message, /收藏和歌单未全部同步.*写入权限/);
  const missing = acquireResult({ status: 'failed', track_id: 7, want_playlists: ['demo~list'] });
  assert.match(missing.message, /歌单未同步.*写入权限/);
  assert.doesNotMatch(missing.message, /收藏/);
});

test('服务端已有检查提示时只提示一次，只有原任务详情能就地重试', () => {
  const message = '已存好，曲库还没扫到，歌单未同步。请先确认转存目录在目标曲库的扫描范围内，再重试';
  const task = { status: 'failed', track_id: 7, message } as const;
  const other = acquireResult(task);
  assert.equal(other.outcome, 'unindexed');
  assert.match(other.message, /已存好.*歌单未同步.*扫描范围.*网页.*原任务.*重试这首/);
  for (const word of ['扫描范围', '重试']) assert.equal(other.message.indexOf(word), other.message.lastIndexOf(word));
  const here = acquireResult(task, true);
  assert.match(here.message, /扫描范围.*入库后.*重试这首/);
  assert.doesNotMatch(here.message, /网页|设置|收藏/);
  const indexed = acquireResult({ status: 'failed', message: '已入库，收藏未同步。请先核对目标曲库的扫描范围和写入权限，再重试' });
  assert.match(indexed.message, /收藏未同步.*写入权限.*网页.*原任务.*重试这首/);
  assert.doesNotMatch(indexed.message, /歌单|扫描范围|再重试/);
});

test('任务完成不等于已入库，关闭自动扫描和无回写请求都不提示重试', () => {
  const done = { status: 'done' } as const;
  const saved = acquireResult({ ...done, message: '已存好，自动扫描已关闭' });
  assert.equal(saved.outcome, 'saved');
  assert.doesNotMatch(saved.message, /扫描范围|重试/);
  assert.equal(acquireResult({ ...done, message: '已存进文件夹' }).outcome, 'saved');
  const waiting = acquireResult({ ...done, message: '已存好，曲库还没扫到' });
  assert.equal(waiting.outcome, 'unindexed');
  assert.match(waiting.message, /转存目录.*扫描范围/);
  assert.doesNotMatch(waiting.message, /重试/);
  assert.equal(acquireResult({ ...done, track_id: 7 }).outcome, 'done');
  assert.equal(acquireResult({ status: 'scanning', saved_path: 'demo.flac' }).outcome, 'scanning');
  assert.equal(acquireResult({ status: 'existed' }).outcome, 'existed');
});

test('关闭自动扫描时，批量写入只提示排队的歌曲需要手动加入', () => {
  const target = { id: 'demo~list', name: '示例歌单', status: 'changed', added: 2, queued: 3 } as const;
  const [added, queued] = playlistResults(target, false, false);
  assert.deepEqual([added.action, queued.action], ['list', 'progress']);
  assert.match(added.title, /2/);
  assert.match(queued.title, /3/);
  assert.match(queued.detail, /手动加入/);
  assert.doesNotMatch(added.detail + queued.detail, /自动加入|重试/);
});
