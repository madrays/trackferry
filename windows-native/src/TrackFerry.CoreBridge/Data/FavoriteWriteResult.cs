using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed record FavoriteLocation(string Id, string Name);

public sealed record FavoriteState(bool IsFavorite, IReadOnlyList<FavoriteLocation> Locations, bool HasLocations)
{
    public bool NeedsChoice => Locations.Count > 1;
    public bool NeedsConfirm => Locations.Count > 1 || (IsFavorite && !HasLocations);
}

public sealed record FavoriteWriteTarget(string Id, string Name, string Status, string Message = "")
{
    public bool Ok => Status is "changed" or "unchanged" or "queued";
    public bool Retryable => Status is "failed" or "unconfirmed";
    public string FailureDetail => Ok ? "" : !string.IsNullOrWhiteSpace(Message) ? Message.Trim()
        : Status == "skipped" ? "已跳过" : Status == "unconfirmed" ? "未确认结果" : "没能更新";
}

public sealed record FavoriteWriteOutcome(
    bool Confirmed, bool IsFavorite, IReadOnlyList<FavoriteWriteTarget> Targets, bool HasTargets = true, string? Error = null)
{
    public bool Incomplete => Targets.Any(t => !t.Ok);
    public bool Queued => Targets.Any(t => t.Status == "queued");
    public IReadOnlyList<string> FailedIds => Targets.Where(t => t.Retryable).Select(t => t.Id).ToArray();
    public string Problems => string.Join("；", Targets.Where(t => !t.Ok).Select(t => $"{t.Name}：{t.FailureDetail}"));

    private static FavoriteWriteOutcome Fail(bool favorite, string error, bool hasTargets = false) =>
        new(false, favorite, Array.Empty<FavoriteWriteTarget>(), hasTargets, error);

    private static string Str(JsonElement el, string prop) =>
        el.TryGetProperty(prop, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString()?.Trim() ?? "" : "";

    private static bool TryBool(JsonElement root, string prop, out bool value)
    {
        if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty(prop, out var el) && el.ValueKind is JsonValueKind.True or JsonValueKind.False)
        {
            value = el.GetBoolean();
            return true;
        }
        value = false;
        return false;
    }

    public FavoriteWriteOutcome WithRetry(FavoriteWriteOutcome retry, IReadOnlyList<string> retriedIds)
    {
        if (!retry.Confirmed) return this with { Error = retry.Error };
        var byId = retry.Targets.ToDictionary(t => t.Id, StringComparer.Ordinal);
        if (retriedIds.Count == 0 || byId.Count != retriedIds.Count || !retriedIds.All(byId.ContainsKey))
            return this with { Error = "未收到全部重试结果，请刷新后核对" };
        return new(true, retry.IsFavorite, Targets.Select(t => byId.TryGetValue(t.Id, out var u) ? u : t).ToArray(), HasTargets: true);
    }

    internal static List<FavoriteLocation> ParseLocations(JsonElement arr, bool strict)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var list = new List<FavoriteLocation>();
        foreach (var item in arr.EnumerateArray())
        {
            var id = item.ValueKind == JsonValueKind.Object ? Str(item, "id") : "";
            if (id.Length == 0) { if (strict) throw new InvalidOperationException("无法确认收藏位置"); continue; }
            var name = Str(item, "name");
            if (seen.Add(id)) list.Add(new(id, name.Length > 0 ? name : id));
        }
        return list;
    }

    public static FavoriteState ParseState(string json)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        if (!TryBool(root, "favorite", out var favorite)) throw new InvalidOperationException("无法确认收藏状态");
        if (!root.TryGetProperty("locations", out var locEl) || locEl.ValueKind != JsonValueKind.Array)
            return new(favorite, Array.Empty<FavoriteLocation>(), HasLocations: false);
        var locations = ParseLocations(locEl, strict: true);
        return new(favorite, locations, HasLocations: !favorite || locations.Count > 0);
    }

    public static FavoriteWriteOutcome Parse(string json, bool desired, IReadOnlyList<string> requestedTargets)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (!TryBool(root, "favorite", out var actual)) return Fail(!desired, "服务端未确认收藏状态");
            if (!root.TryGetProperty("targets", out var targetsEl) || targetsEl.ValueKind == JsonValueKind.Null)
                return requestedTargets.Count > 0 || actual != desired ? Fail(!desired, "服务端未确认收藏状态")
                    : new(true, actual, Array.Empty<FavoriteWriteTarget>(), HasTargets: false);
            if (targetsEl.ValueKind != JsonValueKind.Array) return Fail(actual, "未收到有效的收藏结果", true);

            var parsed = new List<FavoriteWriteTarget>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var item in targetsEl.EnumerateArray())
            {
                var id = item.ValueKind == JsonValueKind.Object ? Str(item, "id") : "";
                var status = item.ValueKind == JsonValueKind.Object ? Str(item, "status") : "";
                if (id.Length == 0 || status is not ("changed" or "unchanged" or "queued" or "failed" or "skipped") || !seen.Add(id))
                    return Fail(actual, "未收到有效的收藏结果", true);
                var name = Str(item, "name");
                parsed.Add(new(id, name.Length > 0 ? name : id, status, Str(item, "message")));
            }
            if (parsed.Count == 0 || (requestedTargets.Count > 0 && !seen.SetEquals(requestedTargets)))
                return Fail(actual, "未收到全部收藏结果，请刷新后核对", true);
            if (parsed.All(t => t.Ok) && ((desired && !actual && !parsed.All(t => t.Status == "queued")) || (!desired && requestedTargets.Count == 0 && actual)))
                return Fail(!desired, "服务端未确认收藏状态", true);
            return new(true, actual, parsed, HasTargets: true);
        }
        catch (JsonException) { return Fail(!desired, "收藏结果无法读取"); }
    }
}

public enum FavoriteStepKind { Completed, NeedsChoice, NeedsRetry, Failed }

public sealed record FavoriteStepResult(
    FavoriteStepKind Kind, bool IsFavorite, string Message, IReadOnlyList<FavoriteLocation>? Choices = null,
    FavoriteWriteOutcome? Outcome = null, bool Desired = false, bool LegacyAll = false, string? PickedName = null, string? SessionKey = null);

public static class FavoriteRules
{
    public static string? BlockReason(TrackItem track) => !track.CanPlay ? "这首歌暂不可播"
        : track.Id.StartsWith("remote:", StringComparison.Ordinal) ? "这首是音箱自己在放的，不在曲库里，收藏不了" : null;

    public static bool CanFavorite(TrackItem track) => BlockReason(track) is null;

    public static string FormatSuccess(TrackItem track, bool desired, FavoriteWriteOutcome outcome, string? pickedName) => desired
        ? (outcome.Queued ? $"已收藏《{track.Title}》，部分曲库正在转存，完成后自动同步" : $"已收藏《{track.Title}》")
        : !string.IsNullOrWhiteSpace(pickedName)
            ? $"已从「{pickedName}」移除《{track.Title}》的收藏"
            : $"已从所有收藏位置移除《{track.Title}》";
}
