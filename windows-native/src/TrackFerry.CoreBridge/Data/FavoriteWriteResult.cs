using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

/// <summary>收藏存在的一个位置：Id 是写入目标（local / feiniu / ...），Name 给界面展示。</summary>
public sealed record FavoriteLocation(string Id, string Name);

/// <summary>一首歌当前的收藏状态。HasLocations 为 false 表示旧服务端没给位置信息，取消会撤掉全部。</summary>
public sealed record FavoriteState(bool IsFavorite, IReadOnlyList<FavoriteLocation> Locations, bool HasLocations)
{
    public bool NeedsChoice => Locations.Count > 1;
}

/// <summary>收藏写入单个位置的结果。</summary>
public sealed record FavoriteWriteTarget(string Id, string Name, string Status, string Message = "")
{
    public bool Ok => Status is "changed" or "unchanged" or "queued";
    public bool Retryable => Status is "failed" or "unconfirmed";

    public string Detail => !string.IsNullOrWhiteSpace(Message) ? Message.Trim() : Status switch
    {
        "changed" => "已更新",
        "queued" => "正在转存到曲库，完成后自动同步",
        "skipped" => "已跳过",
        "failed" => "没能更新",
        "unconfirmed" => "未确认结果",
        _ => "没变化"
    };
}

/// <summary>一次收藏或取消收藏写入的解析结果。只移除部分位置时 IsFavorite 仍可为 true。</summary>
public sealed record FavoriteWriteOutcome(
    bool Confirmed,
    bool IsFavorite,
    IReadOnlyList<FavoriteWriteTarget> Targets,
    bool HasTargets = true,
    string? Error = null)
{
    public bool Incomplete => Targets.Any(t => !t.Ok);
    public bool Queued => Targets.Any(t => t.Status == "queued");
    public IReadOnlyList<string> FailedIds => Targets.Where(t => t.Retryable).Select(t => t.Id).ToArray();
    public string Problems => string.Join("；", Targets.Where(t => !t.Ok).Select(t => $"{t.Name}：{t.Detail}"));

    public FavoriteWriteOutcome WithRetry(FavoriteWriteOutcome retry, IReadOnlyList<string> retriedIds)
    {
        if (!retry.Confirmed) return this with { Error = retry.Error };
        var byId = retry.Targets.ToDictionary(t => t.Id, StringComparer.Ordinal);
        if (retriedIds.Count == 0 || byId.Count != retriedIds.Count || !retriedIds.All(byId.ContainsKey))
            return this with { Error = "未收到全部重试结果，请刷新后核对" };
        var merged = Targets.Select(t => byId.TryGetValue(t.Id, out var updated) ? updated : t).ToArray();
        return new FavoriteWriteOutcome(true, retry.IsFavorite, merged, HasTargets: true);
    }

    public static FavoriteState ParseState(string json)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        if (root.ValueKind != JsonValueKind.Object ||
            !root.TryGetProperty("favorite", out var favEl) ||
            favEl.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            throw new InvalidOperationException("无法确认收藏状态");
        }
        var favorite = favEl.GetBoolean();
        if (!root.TryGetProperty("locations", out var locEl) || locEl.ValueKind != JsonValueKind.Array)
        {
            return new FavoriteState(favorite, Array.Empty<FavoriteLocation>(), HasLocations: false);
        }

        var seen = new HashSet<string>(StringComparer.Ordinal);
        var locations = new List<FavoriteLocation>();
        foreach (var item in locEl.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object) throw new InvalidOperationException("无法确认收藏位置");
            var id = item.TryGetProperty("id", out var idEl) && idEl.ValueKind == JsonValueKind.String
                ? idEl.GetString()?.Trim() ?? ""
                : "";
            if (id.Length == 0) throw new InvalidOperationException("无法确认收藏位置");
            var name = item.TryGetProperty("name", out var nameEl) && nameEl.ValueKind == JsonValueKind.String
                ? nameEl.GetString()?.Trim() ?? ""
                : "";
            if (seen.Add(id))
                locations.Add(new FavoriteLocation(id, name.Length > 0 ? name : id));
        }

        return new FavoriteState(favorite, locations, HasLocations: !favorite || locations.Count > 0);
    }

    public static FavoriteWriteOutcome Parse(string json, bool desired, IReadOnlyList<string> requestedTargets)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object ||
                !root.TryGetProperty("favorite", out var favEl) ||
                favEl.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
            {
                return new FavoriteWriteOutcome(false, !desired, Array.Empty<FavoriteWriteTarget>(), HasTargets: false, Error: "服务端未确认收藏状态");
            }
            var actualFavorite = favEl.GetBoolean();
            if (!root.TryGetProperty("targets", out var targetsEl) || targetsEl.ValueKind == JsonValueKind.Null)
            {
                if (requestedTargets.Count > 0 || actualFavorite != desired)
                    return new FavoriteWriteOutcome(false, !desired, Array.Empty<FavoriteWriteTarget>(), HasTargets: false, Error: "服务端未确认收藏状态");
                return new FavoriteWriteOutcome(true, actualFavorite, Array.Empty<FavoriteWriteTarget>(), HasTargets: false);
            }
            if (targetsEl.ValueKind != JsonValueKind.Array)
                return new FavoriteWriteOutcome(false, actualFavorite, Array.Empty<FavoriteWriteTarget>(), HasTargets: true, Error: "未收到有效的收藏结果");

            var parsed = new List<FavoriteWriteTarget>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var item in targetsEl.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object)
                    return new FavoriteWriteOutcome(false, actualFavorite, Array.Empty<FavoriteWriteTarget>(), HasTargets: true, Error: "未收到有效的收藏结果");
                var id = item.TryGetProperty("id", out var idEl) && idEl.ValueKind == JsonValueKind.String ? idEl.GetString()?.Trim() ?? "" : "";
                var status = item.TryGetProperty("status", out var stEl) && stEl.ValueKind == JsonValueKind.String ? stEl.GetString() ?? "" : "";
                if (id.Length == 0 || status is not ("changed" or "unchanged" or "queued" or "failed" or "skipped") || !seen.Add(id))
                    return new FavoriteWriteOutcome(false, actualFavorite, Array.Empty<FavoriteWriteTarget>(), HasTargets: true, Error: "未收到有效的收藏结果");
                var name = item.TryGetProperty("name", out var nameEl) && nameEl.ValueKind == JsonValueKind.String ? nameEl.GetString()?.Trim() ?? "" : "";
                var message = item.TryGetProperty("message", out var msgEl) && msgEl.ValueKind == JsonValueKind.String ? msgEl.GetString()?.Trim() ?? "" : "";
                parsed.Add(new FavoriteWriteTarget(id, name.Length > 0 ? name : id, status, message));
            }

            if (parsed.Count == 0 || (requestedTargets.Count > 0 && !seen.SetEquals(requestedTargets)))
                return new FavoriteWriteOutcome(false, actualFavorite, Array.Empty<FavoriteWriteTarget>(), HasTargets: true, Error: "未收到全部收藏结果，请刷新后核对");

            return new FavoriteWriteOutcome(true, actualFavorite, parsed, HasTargets: true);
        }
        catch (JsonException)
        {
            return new FavoriteWriteOutcome(false, !desired, Array.Empty<FavoriteWriteTarget>(), HasTargets: false, Error: "收藏结果无法读取");
        }
    }
}

public enum FavoriteStepKind
{
    Completed,
    NeedsChoice,
    NeedsRetry,
    Failed
}

/// <summary>一次收藏交互步骤的结果，供主窗口、播放页、列表行与迷你窗统一处理。</summary>
public sealed record FavoriteStepResult(
    FavoriteStepKind Kind,
    bool IsFavorite,
    string Message,
    IReadOnlyList<FavoriteLocation>? Choices = null,
    FavoriteWriteOutcome? Outcome = null,
    bool Desired = false,
    bool LegacyAll = false);

public static class FavoriteMessages
{
    public static string FormatSuccess(TrackItem track, bool desired, FavoriteWriteOutcome outcome, bool legacyAll, string? pickedName)
    {
        if (desired)
        {
            return outcome.Queued
                ? $"已收藏《{track.Title}》，部分曲库正在转存，完成后自动同步"
                : $"已收藏《{track.Title}》";
        }
        if (legacyAll || !outcome.HasTargets)
            return $"服务端未提供收藏位置，已撤掉《{track.Title}》的全部收藏";
        if (!string.IsNullOrWhiteSpace(pickedName))
        {
            return outcome.IsFavorite
                ? $"已从「{pickedName}」移除《{track.Title}》的收藏，其余位置仍保留"
                : $"已从「{pickedName}」移除《{track.Title}》的收藏";
        }
        return $"已从所有收藏位置移除《{track.Title}》";
    }
}
