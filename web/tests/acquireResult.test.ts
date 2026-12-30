import assert from 'node:assert/strict';
import { test } from 'node:test';
import { acquireResult, manualPlaylistMessage } from '../src/components/acquireResult.ts';

test('转存失败按保存、入库的实际结果说明原因，重试前先核对扫描范围', () => {
  const failed = { status: 'failed' } as const;
  const download = acquireResult({ ...failed, message: '下载到一半断了' });
  const saved = acquireResult({ ...failed, saved_path: 'demo.flac' });
  const indexed = acquireResult({ ...failed, track_id: 7, saved_path: 'demo.flac' });
  assert.equal(download.outcome, 'downloadFailed');
  assert.doesNotMatch(download.message, /扫描范围/);
  assert.equal(saved.outcome, 'unindexed');
  assert.match(saved.message, /转存目录.*扫描范围.*重试/);
  assert.equal(indexed.outcome, 'unsynced');
  assert.match(indexed.message, /写入权限.*重试/);
  assert.equal(acquireResult(failed).outcome, 'failed');
});

test('没有路径也能读旧消息，新消息直接展示，不重复提醒', () => {
  const old = acquireResult({ status: 'failed', message: '已存好，曲库还没扫到，收藏和歌单没同步；点重试再同步' });
  assert.equal(old.outcome, 'unindexed');
  assert.match(old.message, /已存好.*扫描范围.*重试/);
  assert.equal(old.message.indexOf('重试'), old.message.lastIndexOf('重试'));
  assert.equal(acquireResult({ status: 'failed', message: '曲库里已经有了，但收藏和歌单没同步上' }).outcome, 'unsynced');
  const message = '已存好，曲库还没扫到，歌单未同步。请先确认转存目录在目标曲库的扫描范围内，再重试';
  assert.equal(acquireResult({ status: 'failed', message }).message, message);
  assert.equal(acquireResult({ status: 'failed', track_id: 7, message }).outcome, 'unindexed');
});

test('任务完成不等于已入库，关闭自动扫描和无回写请求都不提示重试', () => {
  const done = { status: 'done' } as const;
  const saved = acquireResult({ ...done, message: '已存好，自动扫描已关闭' });
  assert.equal(saved.outcome, 'saved');
  assert.doesNotMatch(saved.message, /扫描范围|重试/);
  assert.equal(acquireResult({ ...done, message: '已存进文件夹' }).outcome, 'saved');
  const waiting = acquireResult({ ...done, message: '已存好，曲库还没扫到' });
  assert.equal(waiting.outcome, 'unindexed');
  assert.doesNotMatch(waiting.message, /重试/);
  assert.equal(acquireResult({ ...done, track_id: 7 }).outcome, 'done');
  assert.equal(acquireResult({ status: 'scanning', saved_path: 'demo.flac' }).outcome, 'scanning');
  assert.equal(acquireResult({ status: 'existed' }).outcome, 'existed');
});

test('关闭自动扫描时，批量写入只提示排队的歌曲需要手动加入', () => {
  const target = { id: 'demo~list', name: '示例歌单', status: 'changed', added: 2, queued: 3 } as const;
  const message = manualPlaylistMessage(target.name, [target]);
  assert.match(message, /新增 2 首.*3 首已排队.*手动加入/);
  assert.doesNotMatch(message, /自动加入|重试/);
});
