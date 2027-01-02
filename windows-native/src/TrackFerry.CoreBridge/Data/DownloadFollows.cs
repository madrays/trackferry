using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

// 只记主动选择的列表。文件归属和版本仍以下载清单为准。
public sealed record DownloadFollow(string Scope, string Id, string Name);

public sealed partial class CoreMusicRepository
{
    public async Task FillDownloadsAsync(string list, CancellationToken ct)
    {
        if (!CanAutoDownload) return;
        var scope = PlaybackCache.WmaScope;
        var account = AccountGeneration;
        bool Current() => !ct.IsCancellationRequested && account == AccountGeneration &&
            scope == PlaybackCache.WmaScope && CanAutoDownload;
        var tracks = await GetPlaylistTracksAsync(list, ct).ConfigureAwait(false);
        if (!Current()) return;
        var plan = await PlanDownloadsAsync(tracks, ct).ConfigureAwait(false);
        if (Current() && plan.Pending.Count > 0)
            await DownloadAsync(plan, ct, automatic: true).ConfigureAwait(false);
    }
}
