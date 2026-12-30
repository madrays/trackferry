using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    internal IWmaAudioEngine? WmaEngine { get; set; }

    // 曲库、榜单和接力都只认发布出来的格式。旧数据只有源编码，或标记为分轨时不请求整轨。
    internal static TrackItem WithWmaMetadata(TrackItem track, JsonElement row)
    {
        if (!string.Equals(track.Format, "wma", StringComparison.OrdinalIgnoreCase)) return track;
        var path = GetStr(row, "folder_rel") ?? GetStr(row, "path") ?? "";
        var format = GetStr(row, "format");
        // 镜像把 format 存成 codec。只凭旧数据的源编码不能认定是独立文件。
        if (format is null && GetStr(row, "source_kind") == "files" && GetStr(row, "media_version") is { Length: > 0 } &&
            path.EndsWith(".wma", StringComparison.OrdinalIgnoreCase))
            format = GetStr(row, "codec");
        if (!string.Equals(format, "wma", StringComparison.OrdinalIgnoreCase) ||
            GetBool(row, "strm") || path.EndsWith(".strm", StringComparison.OrdinalIgnoreCase) ||
            !row.TryGetProperty("id", out var id) || !long.TryParse(id.ToString(), out var number) || number <= 0 ||
            GetBool(row, "dts") || GetBool(row, "is_cue") || GetBool(row, "isCue") ||
            row.TryGetProperty("cue", out var cue) && cue.ValueKind is not (JsonValueKind.False or JsonValueKind.Null))
            return track with { Format = "" };
        return track with
        {
            Origin = GetStr(row, "source_kind") ?? GetStr(row, "origin") ?? "",
            MediaRevision = GetStr(row, "media_version") is { Length: > 0 } version
                ? version : $"{GetLong(row, "added_ms")}:{GetLong(row, "size")}"
        };
    }

    private async Task<string> ResolveWmaAsync(TrackItem track, AudioQuality quality, CancellationToken ct)
    {
        if (!track.CanPlay) throw new InvalidOperationException("无法播放这首歌。");
        var scope = PlaybackCache.WmaScope;
        // 断线时没有内外网档位，仍可打开本账号已存的原件。手动限制音质时沿用指定的档位。
        var offline = _routeManager.CurrentRoute == NetworkRouteKind.Disconnected &&
            _routeManager.CurrentConfig?.ManualQualityOverride is null && !_routeManager.IsWeakNetworkSimulated;
        var original = (quality == AudioQuality.Original || offline) && WmaEngine is { } engine &&
            await engine.CanPlayWmaAsync(ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (scope != PlaybackCache.WmaScope) throw new OperationCanceledException();

        // 原件下载与兼容播放各自独立。旧清单仅按歌曲 ID 索引，无法确认账号、版本和格式。
        if (quality != AudioQuality.Original)
        {
            var file = TryGetCompletedOfflineFile(PlaybackCache.WmaDownloadKey(track, quality));
            if (file is not null && MatchesWmaFile(file, false)) return file;
        }
        if (original)
        {
            var file = TryGetCompletedOfflineFile(PlaybackCache.WmaDownloadKey(track, AudioQuality.Original));
            if (file is not null && MatchesWmaFile(file, true)) return file;
        }
        return WmaStream(track, quality, original && quality == AudioQuality.Original);
    }

    internal string WmaCompatibilityStream(TrackItem track) =>
        WmaStream(track, _routeManager.ResolveEffectiveQuality(), false);

    private string WmaStream(TrackItem track, AudioQuality quality, bool original)
    {
        var root = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(root)) return "";
        return $"{root}/api/client/v1/stream/{Uri.EscapeDataString(track.Id)}?quality={QualityParameter(quality)}&wma={(original ? "original" : "mp3")}";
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

    internal static bool MatchesWmaFile(string path, bool original)
    {
        if (!path.EndsWith(original ? ".wma" : ".mp3", StringComparison.OrdinalIgnoreCase)) return false;
        try
        {
            using var file = File.OpenRead(path);
            if (file.Length <= 1024) return false;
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
        PlaybackCache.TrimStreams();
        return saved;
    }

    private async Task<DownloadTaskItem> DownloadWmaAsync(TrackItem track, AudioQuality quality, string taskId,
        string url, CancellationToken ct)
    {
        var key = PlaybackCache.WmaDownloadKey(track, quality);
        var original = quality == AudioQuality.Original;
        var path = track.CanPlay ? await SaveAudioAsync(url + (original ? "&wma=original" : "&wma=mp3"),
            GetOfflineFilePrefix(key), null, null, ct, original ? ".wma" : ".mp3").ConfigureAwait(false) : null;
        if (path is null || key != PlaybackCache.WmaDownloadKey(track, quality))
            return new(taskId, track.Id, track.Title, track.ArtistName, quality, 0, 0, "Failed", DateTimeOffset.UtcNow);
        var size = new FileInfo(path).Length;
        var done = new DownloadTaskItem(taskId, track.Id, track.Title, track.ArtistName, quality,
            size, size, "Completed", DateTimeOffset.UtcNow) { WmaDownloadKey = key };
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
