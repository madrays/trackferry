using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;

namespace TrackFerry.CoreBridge.Data;

internal abstract class LibraryPlaybackQueue : IDisposable
{
    internal sealed record Page(int Count, int Offset, IReadOnlyList<TrackItem?> Rows);
    internal sealed record Selection(int Index, Page Page, TrackItem Track);

    internal abstract Page Read(int offset, int limit);
    internal abstract Selection? Select(int index, int pageSize, int step, bool wrap, ulong? shuffleSeed);
    internal abstract int Insert(int index, TrackItem track);
    internal abstract int Move(int from, int to);
    internal abstract int Remove(int index);
    internal abstract int Arrange(int index, bool shuffle);
    public abstract void Dispose();

    // 绝对位置标识一次出现。不能按歌曲编号去重，或把空位压到前面。
    internal IEnumerable<(int Index, TrackItem? Track)> Entries(CancellationToken ct)
    {
        int? count = null;
        for (var offset = 0; count is null || offset < count; )
        {
            ct.ThrowIfCancellationRequested();
            var page = Read(offset, 240);
            count ??= page.Count;
            if (page.Count != count || page.Offset != offset || page.Rows.Count == 0 && offset < count)
                throw new InvalidDataException("播放列表已变化，请重试");
            foreach (var row in page.Rows) yield return (offset++, row);
        }
    }

    internal int Locate(string id, int hint, CancellationToken ct)
    {
        if (hint >= 0 && Read(hint, 1).Rows.FirstOrDefault()?.Id == id) return hint;
        foreach (var row in Entries(ct))
            if (row.Track?.Id == id) return row.Index;
        return -1;
    }

    internal TrackItem[] Complete(CancellationToken ct) => Entries(ct).Select(row =>
        row.Track is { CanPlay: true, Id.Length: > 0 } track ? track :
        throw new InvalidDataException($"第 {row.Index + 1} 首已失效，请先移出再试")).ToArray();
}

internal sealed class MirrorPlaybackQueue(
    SafeTfLibraryQueueHandle handle, Func<JsonElement, TrackItem> parse, Func<bool> isCurrent) : LibraryPlaybackQueue
{
    private JsonElement Call(object operation)
    {
        if (!isCurrent()) throw new InvalidDataException("曲库队列所属的服务端已切换");
        var pointer = TfCoreNative.tf_library_queue_call(handle, JsonSerializer.Serialize(operation));
        using var result = JsonDocument.Parse(TfCoreNative.ConsumeJsonString(pointer));
        if (result.RootElement.GetProperty("ok").GetBoolean() && result.RootElement.TryGetProperty("data", out var data))
            return data.Clone();
        throw new InvalidDataException(result.RootElement.TryGetProperty("error", out var fault)
            ? fault.GetString() : "本地曲库队列操作失败");
    }

    internal override Page Read(int offset, int limit) => ParsePage(Call(new { op = "page", offset, limit }));

    internal override Selection? Select(int index, int pageSize, int step, bool wrap, ulong? shuffleSeed)
    {
        var first = -1;
        while (true)
        {
            var data = Call(new { op = "select", index, page_size = pageSize, step, wrap, shuffle_seed = shuffleSeed });
            if (data.ValueKind == JsonValueKind.Null) return null;
            var absolute = data.GetProperty("index").GetInt32();
            if (absolute == first) return null;
            if (first < 0) first = absolute;
            var page = ParsePage(data.GetProperty("page"));
            if (page.Rows[absolute - page.Offset] is { CanPlay: true, Id.Length: > 0 } track)
                return new Selection(absolute, page, track);
            if (step == 0 || page.Count < 2) return null;
            index = absolute + step;
            if (wrap) index = (index + page.Count) % page.Count;
        }
    }

    private Page ParsePage(JsonElement data)
    {
        var rows = data.GetProperty("rows").EnumerateArray().Select(row =>
            row.ValueKind == JsonValueKind.Null ? null :
            row.TryGetProperty("client", out var client) ? client.Deserialize<TrackItem>() : parse(row)).ToArray();
        return new Page(data.GetProperty("count").GetInt32(), data.GetProperty("offset").GetInt32(), rows);
    }

    internal override int Insert(int index, TrackItem track) =>
        Call(new { op = "insert", index, track = new { client = track } }).GetInt32();

    internal override int Move(int from, int to) => Call(new { op = "move", from, to }).GetInt32();

    internal override int Remove(int index) => Call(new { op = "remove", index }).GetInt32();

    /// <summary>随机打开：index 这首排第一、其余真打乱（index 为 -1 时全部打乱）；关掉：回到打乱前的顺序。回 index 这首的新位置。</summary>
    internal override int Arrange(int index, bool shuffle) => Call(new { op = "arrange", index, shuffle }).GetInt32();

    internal void SaveOrder(string path) => Call(new { op = "save", path });

    public override void Dispose() => handle.Dispose();
}
