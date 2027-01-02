using System.Net;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    // 失败项和已保存文件分开。重试沿用原请求的用途，不能用兼容副本顶替手选原件。
    public sealed record FailedDownload(TrackItem Song, AudioQuality Quality, bool ForPlayback, string Reason, string Scope)
    {
        public string Description => $"{Song.Title} · {(ForPlayback ? "下载到本机" : Quality == AudioQuality.Original ? "原件" : "指定音质")} · {Reason}";
    }

    private readonly List<FailedDownload> _failedDownloads = [];
    public IReadOnlyList<FailedDownload> FailedDownloads()
    {
        var scope = PlaybackCache.WmaScope;
        lock (_failedDownloads) return _failedDownloads.Where(x => x.Scope == scope).ToArray();
    }

    public Task<DownloadTaskItem> RetryDownloadAsync(FailedDownload failed, CancellationToken ct = default)
    {
        if (failed.Scope != PlaybackCache.WmaScope) throw new InvalidOperationException("服务器或账号已切换");
        return SaveDownloadAsync(failed.Song, failed.Quality, failed.ForPlayback, ct);
    }

    public Task<DownloadTaskItem> EnqueueDownloadAsync(TrackItem track, AudioQuality quality, CancellationToken ct = default)
        => SaveDownloadAsync(track, quality, forPlayback: false, ct);

    private readonly SemaphoreSlim _downloadWrite = new(1, 1);

    private async Task<DownloadTaskItem> SaveDownloadAsync(TrackItem track, AudioQuality quality, bool forPlayback, CancellationToken ct)
    {
        var scope = PlaybackCache.WmaScope;
        await _downloadWrite.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (scope != PlaybackCache.WmaScope) throw new OperationCanceledException();
            return await WriteDownloadAsync(track, quality, forPlayback, ct).ConfigureAwait(false);
        }
        finally { _downloadWrite.Release(); }
    }

    private async Task<DownloadTaskItem> WriteDownloadAsync(TrackItem track, AudioQuality quality, bool forPlayback, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var scope = PlaybackCache.WmaScope;
        DownloadTaskItem Failed(string reason) => new(Guid.NewGuid().ToString("N"), track.Id, track.Title,
            track.ArtistName, quality, 0, 0, $"Failed: {reason}", DateTimeOffset.UtcNow);
        if (!track.CanPlay || string.IsNullOrWhiteSpace(track.Id)) return Failed("歌曲不可用");
        EnsureDownloadsLoaded();
        DownloadTaskItem task;
        var reason = "未取得完整文件";
        try
        {
            if (track.IsLibraryWma()) task = await DownloadWmaAsync(track, quality, forPlayback, ct).ConfigureAwait(false);
            else if (RestrictLossless(track, quality) && PlaybackCache.DownloadConnection != PreloadConnection.Unmetered)
            {
                reason = "请在非计费网络重试";
                task = Failed(reason);
            }
            else task = await DownloadFileAsync(track, quality, scope, ct).ConfigureAwait(false) ?? Failed(reason);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or HttpRequestException)
        {
            task = Failed(reason);
        }
        ct.ThrowIfCancellationRequested();
        if (scope != PlaybackCache.WmaScope) return Failed("账号已切换");
        lock (_failedDownloads)
        {
            _failedDownloads.RemoveAll(x => x.Scope == scope && x.Song.Id == track.Id && x.Quality == quality &&
                x.ForPlayback == forPlayback && x.Song.MediaRevision == track.MediaRevision);
            if (task.Status != "Completed") _failedDownloads.Add(new(track, quality, forPlayback, reason, scope));
        }
        return task;
    }

    private bool AllowedFile(string extension) => !_wifiOnlyLossless || extension is ".mp3" or ".aac" ||
        PlaybackCache.DownloadConnection == PreloadConnection.Unmetered;

    private bool AcceptDownload(HttpResponseMessage response)
    {
        var headers = response.Content.Headers;
        var type = headers.ContentType?.MediaType?.ToLowerInvariant();
        if (_wifiOnlyLossless && PlaybackCache.DownloadConnection != PreloadConnection.Unmetered &&
            type is not ("audio/mpeg" or "audio/mp3" or "audio/aac")) return false;
        return CompleteResponse(response);
    }

    private static bool CompleteResponse(HttpResponseMessage response)
    {
        var headers = response.Content.Headers;
        if (headers.ContentLength is <= 1024 || headers.ContentEncoding.Any(x => x != "identity")) return false;
        return response.StatusCode switch
        {
            HttpStatusCode.OK => !headers.Contains("Content-Range"),
            HttpStatusCode.PartialContent => headers.ContentLength is long size &&
                headers.ContentRange is { Unit: "bytes", From: 0 } range && range.To == size - 1 && range.Length == size,
            _ => false
        };
    }

    // Downloads are explicit user choices. Prefer the exact variant, then an older
    // pinned copy. Never publish a compatible file under the declared original key.
    private string? PinnedFile(TrackItem track, AudioQuality quality, bool compatibleOnly)
    {
        EnsureDownloadsLoaded();
        bool Usable(string path) => !compatibleOnly || !track.IsOriginal(path);
        string? Find(string options)
        {
            var key = PlaybackCache.DownloadKey(track, options);
            lock (_localDownloads)
            {
                if (!_offlinePaths.TryGetValue(key, out var file) || !File.Exists(file) || !Usable(file)) return null;
                var size = new FileInfo(file).Length;
                return size > 1024 && _localDownloads.Any(x => x.DownloadKey == key && x.Status == "Completed" &&
                    x.TotalBytes == size && x.DownloadedBytes == size) ? file : null;
            }
        }
        foreach (var rate in new[] { quality, AudioQuality.Original, AudioQuality.High320, AudioQuality.Standard192, AudioQuality.Low128 }.Distinct())
        {
            var declaration = compatibleOnly ? "" : Originals(track, rate);
            if (Find(rate.ToString() + declaration) is { } exact) return exact;
            if (declaration.Length > 0 && track.ExtendedFormat() != null &&
                Find(rate.ToString()) is { } legacy && !track.IsOriginal(legacy)) return legacy;
        }
        var previous = TryGetCompletedOfflineFile(track.Id);
        return previous != null && Usable(previous) ? previous : null;
    }

    private async Task<DownloadTaskItem?> DownloadFileAsync(TrackItem track, AudioQuality quality, string scope, CancellationToken ct)
    {
        var root = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(root) || scope != PlaybackCache.WmaScope) return null;
        var reference = long.TryParse(track.Id, out _) || track.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase)
            ? track.Id : "online:" + track.Id;
        var declaration = Originals(track, quality);
        var url = $"{root}/api/client/v1/download/{Uri.EscapeDataString(reference)}?quality={QualityParameter(quality)}{declaration}" +
            $"&title={Uri.EscapeDataString(track.Title)}&artist={Uri.EscapeDataString(track.ArtistName)}";
        var key = PlaybackCache.DownloadKey(track, quality.ToString() + declaration);
        var path = await SaveAudioAsync(url, GetOfflineFilePrefix(key), null, null, ct,
            downloadScope: scope, permanent: true).ConfigureAwait(false);
        if (path == null || scope != PlaybackCache.WmaScope) return null;
        var size = new FileInfo(path).Length;
        var task = new DownloadTaskItem(Guid.NewGuid().ToString("N"), track.Id, track.Title, track.ArtistName,
            quality, size, size, "Completed", DateTimeOffset.UtcNow) { DownloadKey = key };
        lock (_localDownloads)
        {
            _offlinePaths[key] = path;
            _localDownloads.RemoveAll(x => x.FileKey == key);
            _localDownloads.Insert(0, task);
            SaveDownloadsManifest();
        }
        return task;
    }
}
