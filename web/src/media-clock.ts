export interface MediaRange { from: number; to: number }

export function mediaRanges(ranges: TimeRanges): MediaRange[] {
  return Array.from({ length: ranges.length }, (_, index) => ({
    from: ranges.start(index) * 1000,
    to: ranges.end(index) * 1000,
  }));
}

export function sameRanges(a: MediaRange[], b: MediaRange[]): boolean {
  return a.length === b.length && a.every((range, index) => range.from === b[index].from && range.to === b[index].to);
}

/** Whether at least one range has a real positive span (Chromium reports [0, 0] when Range is unsupported). */
export function hasSeekableRange(ranges: readonly MediaRange[]): boolean {
  return ranges.some((range) => Number.isFinite(range.from) && range.to > range.from);
}

/** 现在的区间够不够得着 wanted。边下边放时区间会变长，差一点点（舍入）也算够。 */
export function withinReach(ranges: readonly MediaRange[], wanted: number): boolean {
  return ranges.some((range) => range.to > range.from && range.to >= wanted - 250);
}

export function seekPoint(ranges: readonly MediaRange[], wanted: number): number | null {
  if (!Number.isFinite(wanted)) return null;
  let closest: number | null = null;
  for (const range of ranges) {
    if (!Number.isFinite(range.from) || range.to <= range.from) continue;
    const point = Math.min(range.to, Math.max(range.from, wanted));
    if (closest === null || Math.abs(point - wanted) < Math.abs(closest - wanted)) closest = point;
  }
  return closest;
}

/** 手指在轨道上按 1:1 拖动，离开后只缩小本次横移量，不重算已经拖过的距离。 */
export function touchSeek(start: number, across: number, along: number, size: number, total: number) {
  let previous = along, value = start, moved = false;
  return (x: number, y: number, released = false) => {
    const distance = Math.abs(y - across);
    moved ||= Math.abs(x - along) > 4 || distance > 4;
    if (!moved) return released ? null : value; // 轻点仍按落点定位
    const speed = Math.max(.05, 1 / (1 + Math.max(0, distance - 24) / 24) ** 2);
    value = Math.max(0, Math.min(total, value + (x - previous) * speed * total / Math.max(1, size)));
    previous = x;
    return value;
  };
}
