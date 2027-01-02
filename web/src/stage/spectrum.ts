// 每档取最强的频点，低音区至少分给一个 FFT 格。
export function bandEdges(rate: number, size: number, count = 36) {
  const edges = [1];
  const end = Math.min(16000, rate / 2) * size / rate;
  for (let i = 1; i <= count; i++) {
    edges.push(Math.max(edges[i - 1] + 1, Math.round(2 * (end / 2) ** (i / count))));
  }
  return edges;
}

export function measure(data: Uint8Array, edges: number[], levels: Float32Array) {
  for (let i = 0; i < levels.length; i++) {
    let peak = 0;
    for (let k = edges[i]; k < edges[i + 1]; k++) peak = Math.max(peak, data[k]);
    levels[i] = peak / 255;
  }
}
