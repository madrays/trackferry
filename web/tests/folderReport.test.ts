import assert from 'node:assert/strict';
import test from 'node:test';
import { folderProblems, reportOf, sourceScan, type LibraryStatus, type ScanReport } from '../src/api.ts';

test('扫描明细单列加密 WMA，混合目录不重计，旧服务端仍按原总数显示', () => {
  const root = { name: '合集', tracks: 0, by_name: 0, unreadable: 1, damaged: 3, samples: [] };
  assert.deepEqual(folderProblems(root), { encrypted: 0, damaged: 3 });
  assert.deepEqual(folderProblems({ ...root, encrypted_wma: 2 }), { encrypted: 2, damaged: 1 });
  assert.deepEqual(folderProblems({ ...root, encrypted_wma: 3 }), { encrypted: 3, damaged: 0 });
});

test('多来源的文件夹卡片保留本地跳过原因和例子', () => {
  const base = { started_ms: 1, added: 0, removed: 0, roots: [] };
  const scan: ScanReport = { ...base, source: 'many', skipped: 4, skipped_by: { server: 1, local: 1, format: 2 },
    skipped_some: { server: ['a'], local: ['b'], format: ['c', 'd'] },
    parts: [{ ...base, source: 'feiniu', skipped: 2, skipped_by: { server: 1, format: 1 }, skipped_some: { server: ['a'], format: ['c'] } }] };
  const folder = reportOf(scan, 'files');
  assert.equal(folder?.skipped, 2);
  assert.deepEqual(folder?.skipped_by, { local: 1, format: 1 });
  assert.deepEqual(folder?.skipped_some?.format, ['d']);
  assert.equal(reportOf(scan, 'feiniu')?.skipped, 2);
});

test('同步中只显示本轮已读的歌和目录，结束后显示这一轮的结果', () => {
  const root = (name: string, tracks: number) => ({ name, tracks, damaged: 0, unreadable: 0, by_name: 0, samples: [] });
  const last: ScanReport = { source: 'feiniu', started_ms: 1, finished_ms: 2, added: 8, removed: 0,
    error: '上轮超时', roots: [root('旧甲', 4), root('旧乙', 4)] };
  const lib: LibraryStatus = { running: true, seen: 0, tracks: 8, artists: 3, last };
  assert.equal(sourceScan(lib, 'feiniu', false).report, null);
  lib.seen = 6;
  lib.progress = { source: 'feiniu', started_ms: 3, added: 4, removed: 0, roots: [root('新甲', 4), root('新乙', 1)] };
  const reading = sourceScan(lib, 'feiniu', false);
  assert.equal(reading.count, 6);
  assert.deepEqual(reading.report?.roots, lib.progress.roots);
  assert.equal(reading.report?.error, undefined);
  assert.equal(lib.last?.error, '上轮超时');
  lib.running = false;
  lib.last = { ...lib.progress, finished_ms: 4, error: '本轮超时' };
  assert.equal(sourceScan(lib, 'feiniu', false).report?.error, '本轮超时');
  lib.last = { ...lib.progress, started_ms: 5, finished_ms: 6 };
  assert.equal(sourceScan(lib, 'feiniu', false).report?.error, undefined);
  assert.equal(sourceScan(lib, 'feiniu', false).count, lib.tracks);
});

test('多来源尚未读到自己时，不借用上一轮或其他来源的统计', () => {
  const base = { started_ms: 1, added: 0, removed: 0, roots: [] };
  const old = { ...base, error: '上轮失败', roots: [{ name: '旧', tracks: 9, by_name: 0, damaged: 1, unreadable: 0, samples: [] }] };
  const lib: LibraryStatus = { running: true, seen: 12, tracks: 45, artists: 7,
    last: { ...old, source: 'many', parts: [{ ...old, source: 'feiniu' }, { ...old, source: 'navidrome' }] },
    progress: { ...base, source: 'many', parts: [{ ...base, source: 'emby' }] } };
  for (const source of ['feiniu', 'navidrome', 'files'] as const) {
    const { report, count } = sourceScan(lib, source, true);
    assert.equal(count, 0);
    assert.equal(report?.error, undefined);
    assert.deepEqual(report?.roots ?? [], []);
  }
  lib.progress!.parts!.push({ ...base, source: 'feiniu', roots: [{ ...old.roots[0], name: '新', tracks: 3 }] });
  assert.equal(sourceScan(lib, 'feiniu', true).count, 3);
  assert.equal(sourceScan(lib, 'feiniu', true).report?.error, undefined);
  lib.progress!.parts![1].error = '本轮未读完';
  assert.equal(sourceScan(lib, 'feiniu', true).report?.error, '本轮未读完');
  assert.equal(sourceScan(lib, 'files', true).report?.error, undefined);
});
