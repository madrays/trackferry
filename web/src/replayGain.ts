export interface GainTags {
  replay_gain_db?: number;
  replay_peak?: number;
  replay_album_gain_db?: number;
  replay_album_peak?: number;
}

/** 只用配对的增益和线性峰值。预留峰值余量，异常标签不能无限放大声音。 */
export function replayLevel(tags: GainTags) {
  const album = tags.replay_gain_db == null;
  const db = album ? tags.replay_album_gain_db : tags.replay_gain_db;
  const peak = album ? tags.replay_album_peak : tags.replay_peak;
  if (db == null || !Number.isFinite(db) || Math.abs(db) > 100 ||
      !peak || !Number.isFinite(peak) || peak <= 0) return 1;
  return Math.min(4, 10 ** (db / 20), .98 / peak);
}
