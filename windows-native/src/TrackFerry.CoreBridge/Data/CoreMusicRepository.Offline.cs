using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Audio;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    public async Task RemoveDownloadAsync(DownloadTaskItem item, CancellationToken ct = default)
    {
        // 旧清单没有账号归属，不凭歌曲编号猜测文件。点确认后若又下了同一版，保留新文件。
        if (!item.CanRemove || !item.FileKey.StartsWith(PlaybackCache.WmaScope + "/", StringComparison.Ordinal))
            throw new InvalidOperationException("无法确认下载归属");
        string path;
        lock (_localDownloads)
            path = _offlinePaths.GetValueOrDefault(item.FileKey) ?? "";
        while (true)
        {
            await _downloadWrite.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                if (PlaybackCache.TryRemoveDownload(path, () => RemoveFile(item, path))) return;
            }
            finally { _downloadWrite.Release(); }
            await Task.Delay(750, ct).ConfigureAwait(false);
        }
    }

    private void RemoveFile(DownloadTaskItem item, string path)
    {
        if (!item.FileKey.StartsWith(PlaybackCache.WmaScope + "/", StringComparison.Ordinal))
            throw new InvalidOperationException("账号已切换");
        lock (_localDownloads)
        {
            if (!_localDownloads.Any(x => ReferenceEquals(x, item)) || path != (_offlinePaths.GetValueOrDefault(item.FileKey) ?? ""))
                throw new InvalidOperationException("下载已变化，请刷新");
            var manifest = ReadDownloadsManifest();
            var fields = manifest.EnumerateObject().ToDictionary(p => p.Name, p => p.Value);
            var rows = fields["items"].EnumerateArray().ToArray();
            var keep = rows.Where(x => GetStr(x, "task_id") != item.Id ||
                (GetStr(x, "wma_key") ?? GetStr(x, "download_key")) != item.FileKey).ToArray();
            if (keep.Length != rows.Length - 1) throw new IOException("下载清单已变化");
            if (path.Length > 0 && File.Exists(path))
            {
                var file = new FileInfo(path);
                if (file.Directory is not { Name: "downloads" } dir || !SafeCacheDirectory(dir) ||
                    Path.GetFileNameWithoutExtension(file.Name) != Path.GetFileName(GetOfflineFilePrefix(item.FileKey)) ||
                    !CompleteFile(file) || !AudioExtension(file.Name) || file.Length != item.TotalBytes ||
                    keep.Any(row => string.Equals(GetStr(row, "file_path"), path, StringComparison.OrdinalIgnoreCase)))
                    throw new IOException("文件已变化，无法安全移除");
                file.Delete();
            }
            fields["items"] = JsonSerializer.SerializeToElement(keep);
            WriteDownloadsManifest(fields);
            _localDownloads.Remove(item);
            _offlinePaths.Remove(item.FileKey);
            _manifestFiles?.Remove(path);
        }
    }

    public sealed record DownloadPlan(IReadOnlyList<TrackItem> Pending, int Saved, int Skipped,
        long? Estimate, long? Free, PreloadConnection Network, string Scope, string Directory);

    public Task<DownloadPlan> PlanDownloadsAsync(IReadOnlyList<TrackItem> songs, CancellationToken ct = default) =>
        PlanDownloadsAsync(songs, ct, null);

    private async Task<DownloadPlan> PlanDownloadsAsync(IReadOnlyList<TrackItem> songs, CancellationToken ct, IReadOnlySet<string>? removed)
    {
        var scope = PlaybackCache.WmaScope;
        var folder = DownloadsDir;
        var files = (await GetDownloadTasksAsync(ct).ConfigureAwait(false)).Where(d => d.Status == "Completed")
            .ToLookup(d => d.FileKey);
        var pending = new List<TrackItem>();
        var keys = new HashSet<string>();
        var network = PlaybackCache.DownloadConnection;
        int saved = 0;
        long? bytes = 0;
        foreach (var song in songs)
        {
            ct.ThrowIfCancellationRequested();
            if (!song.CanPlay || string.IsNullOrWhiteSpace(song.Id) || song.Id.StartsWith("remote:") ||
                song.Id.StartsWith("remote-") || song.IsByName) continue;
            var wma = song.IsLibraryWma();
            var quality = wma ? PlaybackQuality(_routeManager.ResolveEffectiveQuality()) : AudioQuality.Original;
            var track = wma ? await WmaIdentityAsync(song, ct).ConfigureAwait(false) : song;
            var original = wma && await CanUseOriginalAsync(quality, ct).ConfigureAwait(false);
            var key = wma ? PlaybackCache.WmaDownloadKey(track, quality, original)
                : PlaybackCache.DownloadKey(track, quality.ToString() + Originals(track, quality));
            if (removed?.Contains(key) == true || !keys.Add(key)) continue;
            lock (_localDownloads)
            {
                if (_offlinePaths.TryGetValue(key, out var path) && File.Exists(path) &&
                    files[key].Any(d => d.TotalBytes > 1024 && d.TotalBytes == new FileInfo(path).Length) &&
                    (!wma || MatchesWmaFile(path, original))) { saved++; continue; }
            }
            if (network is PreloadConnection.Offline or PreloadConnection.Restricted ||
                network != PreloadConnection.Unmetered && RestrictLossless(track, quality)) continue;
            pending.Add(track);
            bytes = track.Duration.TotalSeconds > 0 && track.BitrateKbps > 0
                ? bytes + (long)(track.Duration.TotalSeconds * track.BitrateKbps * 125) : null;
        }
        long? free = null;
        try { free = new DriveInfo(Path.GetPathRoot(folder)!).AvailableFreeSpace; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException) { }
        if (scope != PlaybackCache.WmaScope || folder != DownloadsDir) throw new OperationCanceledException();
        return new(pending, saved, songs.Count - saved - pending.Count, bytes, free, network, scope, folder);
    }

    public Task<string> DownloadAsync(DownloadPlan plan, CancellationToken ct = default, bool automatic = false)
    {
        bool Current() => plan.Scope == PlaybackCache.WmaScope && plan.Directory == DownloadsDir &&
            plan.Network == PlaybackCache.DownloadConnection && (!automatic || CanAutoDownload);
        if (!Current()) throw new OperationCanceledException();
        return IMusicRepository.SaveSelectionAsync(plan.Pending, track => SaveDownloadAsync(track,
            track.IsLibraryWma() ? PlaybackQuality(_routeManager.ResolveEffectiveQuality()) : AudioQuality.Original,
            true, ct), ct, Current);
    }

    public bool CanAutoDownload => PlaybackCache.DownloadConnection == PreloadConnection.Unmetered &&
        _routeManager.CurrentRoute is NetworkRouteKind.LanDirect or NetworkRouteKind.WanHttps;
}
