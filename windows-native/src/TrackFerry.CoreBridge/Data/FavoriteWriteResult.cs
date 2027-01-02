using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed record FavoriteLocation(string Id, string Name);

// 只跟随这次选择、提交和重试，不跨操作保存收藏位置。
internal sealed record FavoriteTrackLink(string OnlineKey, string LibraryId);

public sealed record FavoriteState(bool IsFavorite, IReadOnlyList<FavoriteLocation> Locations)
{
    internal FavoriteTrackLink? TrackLink { get; init; }
    public bool NeedsConfirm => IsFavorite && Locations.Count != 1;
}

public sealed record FavoriteWriteTarget(string Id, string Name, string Status, string Message = "")
{
    public bool Ok => Status is "changed" or "unchanged" or "queued";
    public bool Retryable => Status is "failed" or "unconfirmed";
    public string FailureDetail => Ok ? "" : !string.IsNullOrWhiteSpace(Message) ? Message.Trim()
        : Status == "skipped" ? "已跳过" : Status == "unconfirmed" ? "未确认结果" : "没能更新";
}

public sealed record FavoriteWriteOutcome(
    bool Confirmed, bool IsFavorite, IReadOnlyList<FavoriteWriteTarget> Targets, string? Error = null)
{
    public bool Incomplete => Targets.Any(t => !t.Ok);
    public bool Queued => Targets.Any(t => t.Status == "queued");
    public IReadOnlyList<string> FailedIds => Targets.Where(t => t.Retryable).Select(t => t.Id).ToArray();
    public string Problems => string.Join("；", Targets.Where(t => !t.Ok).Select(t => $"{t.Name}：{t.FailureDetail}"));

    private static FavoriteWriteOutcome Fail(bool favorite, string error) =>
        new(false, favorite, [], error);

    private static string Str(JsonElement el, string prop) =>
        el.TryGetProperty(prop, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString()?.Trim() ?? "" : "";

    private static bool Favorite(JsonElement root) =>
        root.ValueKind == JsonValueKind.Object && root.TryGetProperty("favorite", out var flag) &&
        flag.ValueKind is JsonValueKind.True or JsonValueKind.False ? flag.GetBoolean() : throw new JsonException();

    // Parse 已核对本次回执与请求的位置完全一致，保留此前无须重试的结果。
    public FavoriteWriteOutcome WithRetry(FavoriteWriteOutcome retry)
    {
        var byId = retry.Targets.ToDictionary(t => t.Id, StringComparer.Ordinal);
        return retry with { Targets = Targets.Select(t => byId.GetValueOrDefault(t.Id, t)).ToArray() };
    }

    internal static List<FavoriteLocation> ParseLocations(JsonElement root)
    {
        if (!root.TryGetProperty("locations", out var arr) || arr.ValueKind == JsonValueKind.Null) return [];
        if (arr.ValueKind != JsonValueKind.Array) throw new InvalidOperationException("无法确认收藏位置");
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var list = new List<FavoriteLocation>();
        foreach (var item in arr.EnumerateArray())
        {
            var id = item.ValueKind == JsonValueKind.Object ? Str(item, "id") : "";
            if (id.Length == 0) throw new InvalidOperationException("无法确认收藏位置");
            var name = Str(item, "name");
            if (seen.Add(id)) list.Add(new(id, name.Length > 0 ? name : id));
        }
        return list;
    }

    public static FavoriteState ParseState(JsonElement root)
    {
        var favorite = Favorite(root);
        var locations = ParseLocations(root);
        return new(favorite || locations.Count > 0, locations);
    }

    public static FavoriteWriteOutcome Parse(string json, bool desired, IReadOnlyList<string> requestedTargets)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            var actual = Favorite(root);
            if (!root.TryGetProperty("targets", out var targetsEl) || targetsEl.ValueKind == JsonValueKind.Null)
                return requestedTargets.Count > 0 || actual != desired ? Fail(!desired, "服务端未确认收藏状态")
                    : new(true, actual, []);
            if (targetsEl.ValueKind != JsonValueKind.Array) return Fail(actual, "未收到有效的收藏结果");

            var parsed = new List<FavoriteWriteTarget>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var item in targetsEl.EnumerateArray())
            {
                var id = item.ValueKind == JsonValueKind.Object ? Str(item, "id") : "";
                var status = item.ValueKind == JsonValueKind.Object ? Str(item, "status") : "";
                if (id.Length == 0 || status is not ("changed" or "unchanged" or "queued" or "failed" or "skipped") || !seen.Add(id))
                    return Fail(actual, "未收到有效的收藏结果");
                var name = Str(item, "name");
                parsed.Add(new(id, name.Length > 0 ? name : id, status, Str(item, "message")));
            }
            if (parsed.Count == 0 || (requestedTargets.Count > 0 && !seen.SetEquals(requestedTargets)))
                return Fail(actual, "未收到全部收藏结果，请刷新后核对");
            var queuedOnly = desired && parsed.All(t => t.Status == "queued");
            var checkTotal = desired || requestedTargets.Count == 0;
            if (checkTotal && actual != desired && !queuedOnly && parsed.All(t => t.Ok))
                return Fail(!desired, "服务端未确认收藏状态");
            return new(true, actual, parsed);
        }
        catch (JsonException) { return Fail(!desired, "收藏结果无法读取"); }
    }
}

public enum FavoriteStepKind { Completed, Queued, NeedsChoice, NeedsRetry, Failed }

public sealed record FavoriteStepResult(
    FavoriteStepKind Kind, bool IsFavorite, string Message, IReadOnlyList<FavoriteLocation>? Choices = null,
    FavoriteWriteOutcome? Outcome = null, bool Desired = false, string? PickedName = null, string? SessionKey = null)
{
    internal FavoriteTrackLink? TrackLink { get; init; }
}

public static class FavoriteRules
{
    public static string? BlockReason(TrackItem track) => !track.CanPlay ? "这首歌暂不可播"
        : track.Id.StartsWith("remote:", StringComparison.Ordinal) ? "这首是音箱自己在放的，不在曲库里，收藏不了" : null;

    public static bool CanFavorite(TrackItem track) => BlockReason(track) is null;

    public static FavoriteStepResult Result(TrackItem track, bool desired, FavoriteWriteOutcome outcome, string? pickedName, string session)
    {
        var title = $"《{track.Title}》";
        var (kind, message) = outcome switch
        {
            { Incomplete: true } => (FavoriteStepKind.NeedsRetry, $"{title}的收藏没有全部完成"),
            { IsFavorite: false } when desired => (FavoriteStepKind.Queued, $"{title}已加入转存队列，待同步收藏"),
            _ when desired => (FavoriteStepKind.Completed, $"已收藏{title}" + (outcome.Queued ? "，部分曲库正在转存" : "")),
            _ when pickedName != null => (FavoriteStepKind.Completed, $"已从「{pickedName}」移除{title}的收藏"),
            { IsFavorite: true } => (FavoriteStepKind.Failed, $"{title}仍有收藏，请刷新后核对"),
            _ => (FavoriteStepKind.Completed, $"已从所有收藏位置移除{title}")
        };
        return new(kind, outcome.IsFavorite, message, Outcome: outcome, Desired: desired, PickedName: pickedName, SessionKey: session);
    }
}
