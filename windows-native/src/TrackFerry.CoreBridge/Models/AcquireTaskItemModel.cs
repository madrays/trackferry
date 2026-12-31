using System.Text.RegularExpressions;

namespace TrackFerry.CoreBridge.Models;

public enum AcquireOutcome
{
    Queued, Downloading, Tagging, Scanning, Indexed, Existed, Saved, Unindexed, Unsynced, DownloadFailed, Failed, Unknown
}

public enum AcquireTone { Neutral, Attention, Success, Error }

/// <summary>GET /api/acquire 和提交转存返回的任务。服务端状态决定能否重试，结果说明实际完成到了哪一步。</summary>
public sealed record AcquireTaskItemModel(
    string Id, string Title, string Artist, string State, string? Error = null,
    long TrackId = 0, string? SavedPath = null,
    IReadOnlyList<string>? WantFavorites = null, IReadOnlyList<string>? WantPlaylists = null)
{
    public bool CanRetry => State.Equals("failed", StringComparison.OrdinalIgnoreCase);
    private string Message => Error?.Trim() ?? "";

    // 重试复用原任务，旧的编号和路径可能仍在。与网页 acquireResult 一样，优先认本次消息。
    public AcquireOutcome Outcome => State.ToLowerInvariant() switch
    {
        "queued" => AcquireOutcome.Queued,
        "downloading" => AcquireOutcome.Downloading,
        "tagging" => AcquireOutcome.Tagging,
        "scanning" => AcquireOutcome.Scanning,
        "existed" => AcquireOutcome.Existed,
        "done" or "failed" => CompletedOutcome(Message),
        _ => AcquireOutcome.Unknown
    };

    private AcquireOutcome CompletedOutcome(string message)
    {
        if (CanRetry && message.StartsWith("下载失败", StringComparison.Ordinal)) return AcquireOutcome.DownloadFailed;
        if (message.StartsWith("已存好", StringComparison.Ordinal) || message.StartsWith("已存进文件夹", StringComparison.Ordinal))
            return CanRetry || message.Contains("还没扫到") ? AcquireOutcome.Unindexed : AcquireOutcome.Saved;
        if (TrackId > 0 || message.StartsWith("已入库", StringComparison.Ordinal) || message.StartsWith("曲库里已经有了", StringComparison.Ordinal))
            return CanRetry ? AcquireOutcome.Unsynced : AcquireOutcome.Indexed;
        if (!CanRetry) return AcquireOutcome.Saved;
        if (!string.IsNullOrWhiteSpace(SavedPath)) return AcquireOutcome.Unindexed;
        return message.Length > 0 ? AcquireOutcome.DownloadFailed : AcquireOutcome.Failed;
    }

    public (string Label, AcquireTone Tone) Status => Outcome switch
    {
        AcquireOutcome.Queued => ("排队中", AcquireTone.Neutral),
        AcquireOutcome.Downloading => ("转存中", AcquireTone.Attention),
        AcquireOutcome.Tagging => ("写标签", AcquireTone.Attention),
        AcquireOutcome.Scanning => ("等待入库", AcquireTone.Attention),
        AcquireOutcome.Indexed => ("已入库", AcquireTone.Success),
        AcquireOutcome.Existed => ("曲库已有", AcquireTone.Success),
        AcquireOutcome.Saved => ("已保存", AcquireTone.Success),
        AcquireOutcome.Unindexed => ("已存未入库", AcquireTone.Attention),
        AcquireOutcome.Unsynced => ("已入库未同步", AcquireTone.Attention),
        AcquireOutcome.DownloadFailed => ("下载失败", AcquireTone.Error),
        AcquireOutcome.Failed => ("未完成", AcquireTone.Error),
        _ => (State, AcquireTone.Neutral)
    };

    public string Explanation(bool retryHere)
    {
        var outcome = Outcome;
        if (outcome is not (AcquireOutcome.Unindexed or AcquireOutcome.Unsynced)) return Message;
        var indexed = outcome == AcquireOutcome.Unsynced;
        var reason = Message.Split("。请先", 2)[0];
        const string oldRetry = "；点重试再同步";
        if (reason.EndsWith(oldRetry, StringComparison.Ordinal)) reason = reason[..^oldRetry.Length];

        // 旧消息把两类目标合写，只有原任务能说明要补哪些写入。
        var favorites = WantFavorites?.Count ?? 0;
        var playlists = WantPlaylists?.Count ?? 0;
        var target = (favorites > 0, playlists > 0) switch
        {
            (true, true) => "收藏和歌单",
            (true, false) => "收藏",
            (false, true) => "歌单",
            _ => ""
        };
        var pending = indexed && favorites + playlists > 1 ? "未全部同步" : "未同步";
        if (reason.Length == 0)
            reason = target.Length == 0 ? Status.Label : (indexed ? "已入库" : "已存好") + "，" + target + pending;
        else
            reason = Regex.Replace(reason, "(?:但)?收藏和歌单(?:有的)?没同步上?$", target.Length == 0 ? "同步未完成" : target + pending);

        var check = indexed ? "确认目标曲库有这首歌，并检查写入权限" : "确认转存目录在目标曲库的扫描范围内";
        var message = reason + "。请先" + check;
        if (!CanRetry) return message;
        var where = retryHere ? "" : "在「设置 → 找歌 → 转存」找到原任务，";
        return message + (indexed ? "。" : "。入库后，") + where + "点「重试」";
    }
}
