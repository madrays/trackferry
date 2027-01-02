import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { featureTerms } from './featureTerms.ts';

type Feature = {
  id: string; surface: string; when: string; term?: keyof typeof featureTerms;
  required: string[]; omit?: Record<string, string>; gap?: Record<string, string>;
};
const data = JSON.parse(readFileSync(new URL('../../design/features.json', import.meta.url), 'utf8'));
assert.deepEqual(featureTerms, data.terms);
export const features: Feature[] = data.features;

export function webEntry(id: string, count: number) {
  const f = features.find((item) => item.id === id);
  assert.ok(f, `web 未登记 ${id}`);
  const label = `web ${f.when} ${id}`;
  if (f.gap?.web && count) assert.fail(`${label} 已出现，请移入 required`);
  assert.equal(count, Number(f.required.includes('web')), label);
  return f.term && featureTerms[f.term];
}

export async function noDownload(dialog: import('playwright').Locator, id: string) {
  assert.ok(features.find(f => f.id === id)?.omit?.web, `web ${id} 需要补充下载操作的正例`);
  await dialog.waitFor();
  const buttons = dialog.getByRole('button', { name: /下载|离线缓存|存到本机/ });
  webEntry(id, await buttons.count() + await dialog.locator('a[download]').count());
}
