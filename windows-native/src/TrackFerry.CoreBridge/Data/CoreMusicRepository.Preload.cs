using System.Net;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    private void OnPlaybackRouteChanged(object? sender, NetworkRouteKind route)
    {
        if (route is NetworkRouteKind.LanDirect or NetworkRouteKind.WanHttps) _lastConnectedRoute = route;
        if (route == NetworkRouteKind.Disconnected) PlaybackCache.Interrupt();
        else PlaybackCache.Reset(routeChanged: true);
    }

    // 原文件和在线歌都可能返回无损文件。没有把握时优先遵守下载页已有的限制。
    internal bool RestrictLossless(TrackItem track, AudioQuality quality) =>
        _wifiOnlyLossless && !track.IsLibraryWma() && (quality == AudioQuality.Original || !long.TryParse(track.Id, out _)) &&
        track.Format?.ToLowerInvariant() is not ("mp3" or "aac");

    internal Task<string?> PreloadAudioAsync(TrackItem track, string uri, string owner, string name, long limit,
        bool metered, Action<long> progress, CancellationToken ct)
    {
        var root = ActiveBaseUrl;
        if (!track.CanPlay || track.IsByName || string.IsNullOrWhiteSpace(root) ||
            !uri.StartsWith(root + "/api/client/v1/stream/", StringComparison.Ordinal)) return Task.FromResult<string?>(null);

        string query;
        string? wmaExtension = null;
        if (long.TryParse(track.Id, out var id))
        {
            if (id <= 0) return Task.FromResult<string?>(null);
            query = $"track={id}";
            foreach (var part in new Uri(uri).Query.TrimStart('?').Split('&'))
            {
                if (part is "quality=320" or "quality=192" or "quality=128") query += "&kbps=" + part[8..];
                else if (part is "codec=aac" or "codec=mp3" ||
                         part.StartsWith("originals=") && "&" + part == Originals(track, AudioQuality.Original)) query += "&" + part;
                else if (track.IsLibraryWma() && part is "wma=original" or "wma=mp3")
                {
                    wmaExtension = part == "wma=original" ? ".wma" : ".mp3";
                    query += "&" + part;
                }
                else if (part != "quality=original") return Task.FromResult<string?>(null);
            }
            if (track.IsLibraryWma() && wmaExtension is null) return Task.FromResult<string?>(null);
        }
        else
        {
            // 正式的 online 参数可能换源并标记不可播。旧服务不认识这个参数时只会拒绝预取。
            var key = track.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? track.Id[7..] : track.Id;
            if (string.IsNullOrWhiteSpace(key) || key.StartsWith("name:", StringComparison.Ordinal)) return Task.FromResult<string?>(null);
            query = "preload_online=" + Uri.EscapeDataString(key);
        }
        var destination = Path.Combine(StreamCacheDirectory, name);
        return SaveAudioAsync($"{root}/api/here/audio?{query}", destination, null,
            new(owner, limit, metered && _wifiOnlyLossless && wmaExtension is null, progress), ct, wmaExtension);
    }

    private sealed record PreloadTransfer(string Owner, long Limit, bool LossyOnly, Action<long> Progress)
    {
        internal const string Header = "X-TrackFerry-Preload";

        internal bool Accepts(HttpResponseMessage response)
        {
            var h = response.Content.Headers;
            var type = h.ContentType?.MediaType?.ToLowerInvariant();
            if (!response.Headers.TryGetValues(Header, out var echoed) || !echoed.SequenceEqual(["1"]) ||
                h.ContentLength is not long length || length <= 1024 || length > Limit ||
                type?.StartsWith("audio/", StringComparison.Ordinal) != true ||
                h.ContentEncoding.Any(c => !c.Equals("identity", StringComparison.OrdinalIgnoreCase))) return false;
            // 服务端转码不可用时可能回退原文件，先看实际返回的类型。
            if (LossyOnly && type is not ("audio/mpeg" or "audio/mp3" or "audio/aac"))
                return false;
            return response.StatusCode switch
            {
                HttpStatusCode.OK => !h.Contains("Content-Range"),
                HttpStatusCode.PartialContent => h.ContentRange is { Unit: "bytes", From: 0 } range &&
                    range.To == length - 1 && range.Length == length,
                _ => false
            };
        }

        internal static string? AudioExtension(ReadOnlySpan<byte> head)
        {
            if (head.Length < 12) return null;
            if (OriginalAudio.Extension(head) is { } extended) return extended;
            if (head.StartsWith("fLaC"u8)) return ".flac";
            if (head.StartsWith("RIFF"u8) && head[8..].StartsWith("WAVE"u8)) return ".wav";
            if (head.StartsWith("OggS"u8)) return ".ogg";
            if (head[4..].StartsWith("ftyp"u8)) return ".m4a";
            if (head[0] == 0xff && (head[1] & 0xf6) == 0xf0) return ".aac";
            if (head.StartsWith("ID3"u8) || head[0] == 0xff && (head[1] & 0xe0) == 0xe0) return ".mp3";
            return null;
        }
    }
}
