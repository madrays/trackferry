import type { Story } from './story';

/** 流转列表里的一行。chain 是音箱自己接着放的一段，songs 从新到旧；其他的一行只有一条。 */
export interface FlowRow { key: string; chain: boolean; songs: Story[] }

/** 同一台音箱接连自动放的歌收成一行，中间有口令或手动点歌就断开。stories 从新到旧。 */
export function gather(stories: Story[]): FlowRow[] {
  const rows: FlowRow[] = [];
  const open = new Map<string, FlowRow>();
  for (const s of stories) {
    const dev = s.run?.device_id ?? s.deviceId ?? '';
    const chain = open.get(dev);
    if (!s.auto) {
      // 用这段之前的那条当名字，连播再往下走也不变。
      if (chain) chain.key = `+${s.key}`;
      open.delete(dev);
      rows.push({ key: s.key, chain: false, songs: [s] });
    } else if (chain) chain.songs.push(s);
    else {
      const row = { key: `+${dev}`, chain: true, songs: [s] };
      open.set(dev, row);
      rows.push(row);
    }
  }
  return rows;
}

/** 点播刚开始时只有实时编号，接管后换成记录编号，两个都认。 */
export const isStory = (s: Story, key: string | null) => s.key === key || (!!s.flow && s.flow === key);
