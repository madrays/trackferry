using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public enum PlaylistAction { List, Progress, Retry }
public sealed record PlaylistResultRow(PlaylistAction Action, string Title, string Detail = "");

// 回执里的 Name 是曲库名，歌单名称和跳转目标都要从当初选中的 PlaylistItem 取。
public sealed record PlaylistWriteTarget(string Id, string Status, string Name = "", string Message = "",
    int Added = 0, int Unchanged = 0, int Queued = 0, int Failed = 0)
{
    public bool Ok => Failed == 0 && Status is "changed" or "unchanged" or "queued";

    public static PlaylistWriteTarget Single(string id, string status, string name = "", string message = "") =>
        new(id, status, name, message, status == "changed" ? 1 : 0, status == "unchanged" ? 1 : 0, status == "queued" ? 1 : 0);

    public IEnumerable<PlaylistResultRow> Rows(bool? autoScan)
    {
        var added = Added > 0 ? $"已加入 {Added} 首" : Status == "changed" ? "已加入" : "";
        var existing = Unchanged > 0 ? $"{Unchanged} 首已在歌单中" : Status == "unchanged" ? "已在歌单中" : "";
        var done = string.Join("，", new[] { added, existing }.Where(s => s.Length > 0));
        if (done.Length > 0) yield return new(PlaylistAction.List, done);
        if (Queued > 0 || Status == "queued")
            yield return new(PlaylistAction.Progress, Queued > 0 ? $"{Queued} 首正在转存" : "正在转存",
                autoScan switch { true => "入库后自动加入", false => "自动扫描已关闭，扫描曲库后请手动加入", _ => "" });
        if (!Ok)
            yield return new(PlaylistAction.Retry, Failed > 0 ? $"{Failed} 首未加入" :
                Status == "unconfirmed" ? "未确认加入" : "未加入", Message);
    }
}

public sealed record PlaylistWriteResult(IReadOnlyList<PlaylistWriteTarget> Targets)
{
    public bool Ok => Targets.Count > 0 && Targets.All(t => t.Ok);
    public string Message => string.Join("、", Targets.Select(t =>
        t.Message.Length > 0 && !t.Ok ? t.Message : t.Status == "unchanged" && t.Unchanged == 1 ? "歌单中已有这首歌" :
        string.Join("，", t.Rows(null).Select(r => r.Title))));

    public static PlaylistWriteResult Unconfirmed(IEnumerable<string> ids, string reason) =>
        new(ids.Distinct().Select(id => new PlaylistWriteTarget(id, "unconfirmed", Message: reason)).ToArray());

    internal static PlaylistWriteResult Read(JsonElement root, IReadOnlyList<string> ids, bool single)
    {
        const string invalid = "未收到有效的写入结果";
        if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty("targets", out var array) || array.ValueKind != JsonValueKind.Array)
            return Unconfirmed(ids, invalid);
        var values = array.EnumerateArray().Where(t => t.ValueKind == JsonValueKind.Object).ToLookup(t => Text(t, "id"));
        return new(ids.Distinct().Select(id =>
        {
            var matches = values[id];
            var t = matches.FirstOrDefault();
            var status = Text(t, "status");
            if (matches.Count() != 1 || status is not ("changed" or "unchanged" or "queued" or "failed" or "skipped"))
                return new PlaylistWriteTarget(id, "unconfirmed", Message: invalid);
            var name = Text(t, "name");
            var message = Text(t, "message").Trim();
            return new PlaylistWriteTarget(id, status, name, message,
                Count(t, "added", single && status == "changed"), Count(t, "unchanged", single && status == "unchanged"),
                Count(t, "queued", single && status == "queued"), Count(t, "failed", false));
        }).ToArray());

        static string Text(JsonElement item, string key) =>
            item.ValueKind == JsonValueKind.Object && item.TryGetProperty(key, out var field) && field.ValueKind == JsonValueKind.String ? field.GetString()! : "";
        static int Count(JsonElement item, string key, bool one) =>
            item.TryGetProperty(key, out var field) && field.ValueKind == JsonValueKind.Number && field.TryGetInt32(out var n) ? n : one ? 1 : 0;
    }
}

/// <summary>一次选择的写入进度。长队列按张记住已完成的批次，失败后从那一批继续。</summary>
public sealed class PlaylistWrite(IReadOnlyList<PlaylistItem> lists, IReadOnlyList<TrackItem> tracks)
{
    private readonly Dictionary<string, PlaylistWriteTarget> _done = new();
    private readonly Dictionary<string, int> _next = new();
    private readonly Dictionary<string, PlaylistWriteTarget> _results = new();
    public IReadOnlyList<PlaylistItem> Lists { get; } = lists;
    public IReadOnlyList<TrackItem> Tracks { get; } = tracks.DistinctBy(t => t.Id).ToArray();
    public PlaylistWriteTarget this[string id] => _results[id];
    public bool Complete => Lists.All(list => _results.TryGetValue(list.Id, out var result) && result.Ok);

    public async Task SubmitAsync(string? retryId,
        Func<string[], TrackItem[], Task<PlaylistWriteResult>> send, Action<int, int>? progress = null,
        Func<string, Task<IReadOnlySet<string>?>>? read = null)
    {
        var pending = Lists.Select(l => l.Id).Where(id => retryId == null ? !_results.ContainsKey(id)
            : id == retryId && _results.TryGetValue(id, out var result) && !result.Ok).ToList();
        if (pending.Count == 0) return;
        IReadOnlySet<string>? existing = null;
        if (retryId != null && Tracks.Any(t => long.TryParse(t.Id, out var number) && number > 0))
        {
            if (read != null) existing = await read(retryId);
            if (existing == null)
            {
                _results[retryId] = _results[retryId] with { Message = "未能核对完整歌单，请稍后重试" };
                return;
            }
        }
        for (var start = _next.GetValueOrDefault(pending[0]); start < Tracks.Count && pending.Count > 0; start += 2000)
        {
            var batch = Tracks.Skip(start).Take(2000).ToArray();
            var part = existing == null ? batch : batch.Where(t => !existing.Contains(t.Id)).ToArray();
            progress?.Invoke(start, batch.Length);
            var ids = pending.ToArray();
            PlaylistWriteResult? response = null;
            try
            {
                if (part.Length > 0) response = await send(ids, part);
            }
            catch (Exception error) when (error is IOException or HttpRequestException or TimeoutException)
            {
                response = PlaylistWriteResult.Unconfirmed(ids, error.Message);
            }
            foreach (var id in ids)
            {
                var target = response == null ? new PlaylistWriteTarget(id, "unchanged")
                    : response.Targets.Single(t => t.Id == id);
                if (target.Ok && (target.Added < 0 || target.Unchanged < 0 || target.Queued < 0 ||
                    (long)target.Added + target.Unchanged + target.Queued != part.Length))
                    target = new(id, "unconfirmed", Message: "回执数量不完整");
                var earlier = _done.GetValueOrDefault(id);
                // 详情只证明存在。只把原回执明确报出的新增数计入这一次。
                var present = batch.Length - part.Length;
                var known = Math.Clamp((_results.GetValueOrDefault(id)?.Added ?? 0) - (earlier?.Added ?? 0), 0, present);
                target = target with
                {
                    Added = (earlier?.Added ?? 0) + target.Added + known,
                    Unchanged = (earlier?.Unchanged ?? 0) + target.Unchanged + present - known,
                    Queued = (earlier?.Queued ?? 0) + target.Queued,
                    Name = target.Name.Length > 0 ? target.Name : earlier?.Name ?? ""
                };
                _results[id] = target;
                if (!target.Ok) pending.Remove(id);
                else
                {
                    _done[id] = target;
                    _next[id] = start + batch.Length;
                }
            }
        }
    }
}
