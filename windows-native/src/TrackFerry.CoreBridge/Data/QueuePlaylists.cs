using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed class QueuePlaylists(IReadOnlyList<TrackItem> rows)
{
    public const int Limit = 2000;
    public IReadOnlyList<TrackItem> Songs { get; } = rows.Where(t => t.CanPlay && !string.IsNullOrWhiteSpace(t.Id) &&
        !t.Id.StartsWith("remote:", StringComparison.Ordinal) && !t.Id.StartsWith("remote-", StringComparison.Ordinal))
        .DistinctBy(t => t.Id).ToArray();
    public int Skipped => rows.Count - Songs.Count;
    public int Count => (Songs.Count + Limit - 1) / Limit;
    public int TitleLimit => Count <= 1 ? 40 : 40 - $" · {Count}".Length;
    public int Saved { get; private set; }
    public string Name(string title, int index) => Count == 1 ? title : $"{title} · {index + 1}";
    private PlaylistWrite? _write;

    public async Task SaveAsync(string title, Func<string, Task<PlaylistItem>> create,
        Func<string[], TrackItem[], Task<PlaylistWriteResult>> send,
        Func<string, Task<IReadOnlySet<string>?>> read, Func<bool> current, Action<int>? progress = null)
    {
        void Check()
        {
            if (!current()) throw new InvalidOperationException("队列或账号已变化，请重新选择");
        }
        while (Saved < Count)
        {
            Check();
            progress?.Invoke(Saved);
            var retry = _write?.Lists[0].Id;
            if (_write == null)
            {
                var list = await create(Name(title, Saved));
                _write = new PlaylistWrite([list], Songs.Skip(Saved * Limit).Take(Limit).ToArray());
                Check();
            }
            await _write.SubmitAsync(retry, (ids, tracks) => { Check(); return send(ids, tracks); }, read: read);
            Check();
            if (!_write.Complete)
            {
                var result = _write[_write.Lists[0].Id];
                throw new InvalidOperationException(result.Message.Length > 0 ? result.Message : "未确认写入，请继续保存");
            }
            Saved++;
            _write = null;
        }
    }
}
