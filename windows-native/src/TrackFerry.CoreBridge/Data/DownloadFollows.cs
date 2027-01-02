using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

// 只记主动选择的列表。文件归属和版本仍以下载清单为准。
public sealed record DownloadFollow(string Scope, string Id, string Name)
{
    // 用户手动移除的版本，在这次跟踪期间不自动下回来。主动下载仍然可用。
    public HashSet<string> Removed { get; init; } = [];
    public void Skip(DownloadTaskItem item) => Removed.Add(item.FileKey);
}

public sealed partial class CoreMusicRepository
{
    public async Task FillDownloadsAsync(DownloadFollow follow, CancellationToken ct)
    {
        if (!CanAutoDownload || !PlaybackCache.BoundTo(follow.Scope)) return;
        var scope = PlaybackCache.WmaScope;
        var account = AccountGeneration;
        bool Current() => !ct.IsCancellationRequested && account == AccountGeneration &&
            scope == PlaybackCache.WmaScope && CanAutoDownload;
        var removed = follow.Removed.ToHashSet();
        var tracks = await GetPlaylistTracksAsync(follow.Id, ct).ConfigureAwait(false);
        if (!Current()) return;
        var plan = await PlanDownloadsAsync(tracks, ct, removed).ConfigureAwait(false);
        if (Current() && plan.Pending.Count > 0)
            await DownloadAsync(plan, ct, automatic: true).ConfigureAwait(false);
    }
}
