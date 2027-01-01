using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    internal IWmaAudioEngine? WmaEngine { get; set; }
    internal bool HasLocalDecoder => WmaEngine?.HasLocalDecoder == true;

    private static string FileStamp(JsonElement row) => $"{GetLong(row, "added_ms")}:{GetLong(row, "size")}";

    private static string MediaRevision(JsonElement row) =>
        GetStr(row, "media_version") is { Length: > 0 } version ? version : FileStamp(row);

    // 只有本机镜像把发布格式改名为 codec。网络条目只给源编码或标记为分轨时不请求整轨。
    internal static TrackItem WithWmaMetadata(TrackItem track, JsonElement row, bool fromMirror = false)
    {
        if (!string.Equals(track.Format, "wma", StringComparison.OrdinalIgnoreCase)) return track;
        var path = GetStr(row, "path") ?? "";
        var relative = GetStr(row, "folder_rel") ?? path;
        var format = GetStr(row, "format");
        // 音乐文件夹的旧镜像还要核对文件版本和后缀，不能只看源编码。
        if (fromMirror && format is null && (GetStr(row, "source_kind") != "files" ||
            GetStr(row, "media_version") is { Length: > 0 } && relative.EndsWith(".wma", StringComparison.OrdinalIgnoreCase)))
            format = GetStr(row, "codec");
        if (!string.Equals(format, "wma", StringComparison.OrdinalIgnoreCase) ||
            GetBool(row, "strm") || relative.EndsWith(".strm", StringComparison.OrdinalIgnoreCase) ||
            !row.TryGetProperty("id", out var id) || !long.TryParse(id.ToString(), out var number) || number <= 0 ||
            GetStr(row, "online") is { Length: > 0 } || GetStr(row, "source") is not (null or "" or "library" or "feiniu") ||
            GetBool(row, "dts") || GetBool(row, "is_cue") || GetBool(row, "isCue") ||
            row.TryGetProperty("cue", out var cue) && cue.ValueKind is not (JsonValueKind.False or JsonValueKind.Null))
            return track with { Format = "" };

        var origin = GetStr(row, "source_kind") is { Length: > 0 } kind ? kind : GetStr(row, "origin") ?? "";
        if (path.StartsWith("fn:file:", StringComparison.Ordinal) ||
            path.EndsWith(".strm", StringComparison.OrdinalIgnoreCase))
            return track with { Format = "" };
        if (origin == "" && path.Length > 0)
        {
            if (path.StartsWith("fn:", StringComparison.Ordinal)) origin = "feiniu";
            else if (!path.Contains(':') && path.EndsWith(".wma", StringComparison.OrdinalIgnoreCase)) origin = "files";
            else return track with { Format = "" };
        }
        if (origin == "files" && relative.Length > 0 &&
            !relative.EndsWith(".wma", StringComparison.OrdinalIgnoreCase))
            return track with { Format = "" };
        return track with
        {
            Format = "wma",
            Origin = origin,
            MediaRevision = MediaRevision(row),
            WmaFileStamp = FileStamp(row),
            Restricted = track.Restricted || GetBool(row, "restricted"),
            Dead = GetStr(row, "dead") ?? track.Dead
        };
    }

    private async Task<TrackItem> WmaIdentityAsync(TrackItem track, CancellationToken ct)
    {
        // 歌单返回的是曲库原始行，通常缺少同步接口的 media_version。仅查本机，不为点歌发起同步。
        if (track.WmaFileStamp is not { } stamp || stamp == "0:0" || track.MediaRevision != stamp) return track;
        TrackItem? local;
        try { local = await GetLocalTrackAsync(track.Id, ct).ConfigureAwait(false); }
        catch (Exception error) when (error is IOException or InvalidDataException or JsonException) { return track; }
        return local is { CanPlay: true } && local.IsLibraryWma() && local.WmaFileStamp == stamp &&
            local.Origin == track.Origin && local.EffectiveSourceKey == track.EffectiveSourceKey
            ? track with { MediaRevision = local.MediaRevision } : track;
    }

    // 预取和正式加载用同一份曲目版本计算缓存键。显式请求音质时仍严格使用请求档位。
    internal async Task<(TrackItem Track, string Uri)> ResolvePlaybackSourceAsync(
        TrackItem track, AudioQuality quality, CancellationToken ct)
    {
        quality = PlaybackQuality(quality);
        if (track.IsLibraryWma())
            return await ResolveWmaAsync(track, quality, ct).ConfigureAwait(false);
        return (track, await ResolveStreamUriAsync(track, quality, ct).ConfigureAwait(false));
    }

    private async Task<(TrackItem Track, string Uri)> ResolveWmaAsync(TrackItem track, AudioQuality quality, CancellationToken ct)
    {
        if (!track.CanPlay) throw new InvalidOperationException("无法播放这首歌。");
        var scope = PlaybackCache.WmaScope;
        track = await WmaIdentityAsync(track, ct).ConfigureAwait(false);
        var original = await CanUseOriginalAsync(quality, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (scope != PlaybackCache.WmaScope) throw new OperationCanceledException();
        if (original)
        {
            var source = WmaSource(track, quality, true);
            if (source.Length != 0) return (track, source);
        }
        return (track, WmaSource(track, quality, false));
    }

    private Task<bool> CanUseOriginalAsync(AudioQuality quality, CancellationToken ct) =>
        quality == AudioQuality.Original && WmaEngine is { } engine
            ? engine.CanPlayWmaAsync(ct) : Task.FromResult(false);

    private NetworkRouteKind _lastConnectedRoute;

    // 断线时选路层返回默认档位，缓存仍须按断线前的实际档位查找。
    private AudioQuality PlaybackQuality(AudioQuality quality)
    {
        if (_routeManager.CurrentRoute != NetworkRouteKind.Disconnected || _routeManager.IsWeakNetworkSimulated ||
            _routeManager.CurrentConfig is not { ManualQualityOverride: null } config) return quality;
        return _lastConnectedRoute == NetworkRouteKind.WanHttps ? config.WanQuality : config.LanQuality;
    }

    internal bool MatchesOfflineWmaOptions(string options, bool original) =>
        options == WmaOptions(PlaybackQuality(_routeManager.ResolveEffectiveQuality()), original);

    internal string WmaCompatibilityStream(TrackItem track) =>
        WmaSource(track, PlaybackQuality(_routeManager.ResolveEffectiveQuality()), false);

    internal static string WmaOptions(AudioQuality quality, bool original) =>
        $"quality={QualityParameter(quality)}&wma={(original ? "original" : "mp3")}";

    private string WmaSource(TrackItem track, AudioQuality quality, bool original)
    {
        if (FindWmaDownload(track, quality, original) is { } pinned) return pinned.Path;
        var options = WmaOptions(quality, original);
        if (_routeManager.CurrentRoute == NetworkRouteKind.Disconnected)
        {
            // 旧版兼容副本可能沿用原件键。只认同一账号、来源、版本下已固定且确为 MP3 的完整文件。
            if (!original && quality == AudioQuality.Original &&
                FindWmaDownload(track, quality, original: false, legacy: true) is { } legacy) return legacy.Path;
            var key = PlaybackCache.StreamKeyForOptions(track, options);
            if (HasLocalDecoder && PlaybackCache.FindStreamFile(key) is { } range) return range;
            var path = Path.Combine(StreamCacheDirectory, key + (original ? ".wma" : ".mp3"));
            return MatchesWmaFile(path, original) ? path : "";
        }
        var root = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(root)) return "";
        return $"{root}/api/client/v1/stream/{Uri.EscapeDataString(track.Id)}?{options}";
    }

    private static bool AcceptsWmaResponse(HttpResponseMessage response, string extension)
    {
        var h = response.Content.Headers;
        var type = h.ContentType?.MediaType?.ToLowerInvariant();
        if (extension == ".wma" ? type != "audio/x-ms-wma" : type is not ("audio/mpeg" or "audio/mp3")) return false;
        if (h.ContentLength is <= 1024 || h.ContentEncoding.Any(c => !c.Equals("identity", StringComparison.OrdinalIgnoreCase))) return false;
        return response.StatusCode switch
        {
            HttpStatusCode.OK => !h.Contains("Content-Range"),
            HttpStatusCode.PartialContent => h.ContentLength is long length &&
                h.ContentRange is { Unit: "bytes", From: 0 } range && range.To == length - 1 && range.Length == length,
            _ => false
        };
    }

    internal static bool MatchesWmaFile(string path, bool original, long? expectedBytes = null)
    {
        if (!path.EndsWith(original ? ".wma" : ".mp3", StringComparison.OrdinalIgnoreCase)) return false;
        try
        {
            using var file = File.OpenRead(path);
            if (file.Length <= 1024 || expectedBytes is long expected && file.Length != expected) return false;
            Span<byte> header = stackalloc byte[16];
            file.ReadExactly(header);
            return PreloadTransfer.AudioExtension(header) == (original ? ".wma" : ".mp3");
        }
        catch (IOException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
    }

    // 只把与请求一致的完整文件交给解码器，防止旧服务返回原流后进入 MP3 缓存。
    internal async Task<string> PrepareWmaFileAsync(string uri, string key, CancellationToken ct)
    {
        var original = WmaAudio.Original(uri);
        var extension = original ? ".wma" : ".mp3";
        var prefix = Path.Combine(StreamCacheDirectory, key);
        if (MatchesWmaFile(prefix + extension, original)) return prefix + extension;
        if (!uri.StartsWith(ActiveBaseUrl + "/api/client/v1/stream/", StringComparison.Ordinal))
            throw new IOException("取流地址已变。");
        var saved = await SaveAudioAsync(uri, prefix, null, null, ct, extension).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (saved is null) throw new IOException("未取到完整的歌曲。");
        return saved;
    }

    private (DownloadTaskItem Task, string Path)? FindWmaDownload(TrackItem track, AudioQuality quality,
        bool original, bool legacy = false)
    {
        EnsureDownloadsLoaded();
        var key = PlaybackCache.WmaDownloadKey(track, quality, original || legacy);
        lock (_localDownloads)
        {
            if (!_offlinePaths.TryGetValue(key, out var path)) return null;
            var task = _localDownloads.Find(item => item.WmaDownloadKey == key && item.TrackId == track.Id &&
                item.Quality == quality && item.Status == "Completed" && item.DownloadedBytes == item.TotalBytes);
            if (task is null || !MatchesWmaFile(path, original, task.DownloadedBytes)) return null;
            return (task, path);
        }
    }

    // 歌曲菜单、歌单和专辑保存供本机播放的文件。指定音质下载仍按用户请求保留原件。
    public Task<string> DownloadSelectionAsync(IReadOnlyList<TrackItem> tracks, CancellationToken ct = default)
    {
        var scope = PlaybackCache.WmaScope;
        return IMusicRepository.SaveSelectionAsync(tracks, track => SaveDownloadAsync(track,
            track.IsLibraryWma() ? PlaybackQuality(_routeManager.ResolveEffectiveQuality()) : AudioQuality.Original,
            forPlayback: true, ct), ct, () => scope == PlaybackCache.WmaScope);
    }

    private async Task<DownloadTaskItem> DownloadWmaAsync(TrackItem track, AudioQuality quality,
        bool forPlayback, CancellationToken ct)
    {
        var taskId = $"dl-{Guid.NewGuid():N}"[..12];
        DownloadTaskItem Failed() =>
            new(taskId, track.Id, track.Title, track.ArtistName, quality, 0, 0, "Failed", DateTimeOffset.UtcNow);
        if (!track.CanPlay) return Failed();
        var scope = PlaybackCache.WmaScope;
        track = await WmaIdentityAsync(track, ct).ConfigureAwait(false);
        var original = forPlayback ? await CanUseOriginalAsync(quality, ct).ConfigureAwait(false)
            : quality == AudioQuality.Original;
        ct.ThrowIfCancellationRequested();
        if (scope != PlaybackCache.WmaScope) return Failed();
        if (FindWmaDownload(track, quality, original) is { } pinned) return pinned.Task;
        var root = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(root)) return Failed();
        var key = PlaybackCache.WmaDownloadKey(track, quality, original);
        var url = $"{root}/api/client/v1/download/{Uri.EscapeDataString(track.Id)}?{WmaOptions(quality, original)}";
        var path = await SaveAudioAsync(url, GetOfflineFilePrefix(key), null, null, ct,
            original ? ".wma" : ".mp3", scope).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (path is null || scope != PlaybackCache.WmaScope) return Failed();
        var size = new FileInfo(path).Length;
        var done = new DownloadTaskItem(taskId, track.Id, track.Title, track.ArtistName, quality,
            size, size, "Completed", DateTimeOffset.UtcNow) { WmaDownloadKey = key, WmaMp3 = !original };
        lock (_localDownloads)
        {
            _offlinePaths[key] = path;
            _localDownloads.RemoveAll(item => item.FileKey == key);
            _localDownloads.Insert(0, done);
            SaveDownloadsManifest();
        }
        return done;
    }
}
