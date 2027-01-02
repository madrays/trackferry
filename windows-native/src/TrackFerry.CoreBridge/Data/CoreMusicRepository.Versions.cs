using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    private string OffsetPath(TrackItem track)
    {
        var id = track.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? track.Id[7..] : track.Id;
        var key = JsonSerializer.Serialize(new[] { PlaybackCache.WmaScope, track.EffectiveSourceKey, track.Origin, id });
        return Path.Combine(_dataDirectory, "lyrics-offsets", Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(key))));
    }

    internal LyricDocument? WithLocalOffset(TrackItem track, LyricDocument? doc)
    {
        if (doc == null || long.TryParse(track.Id, out _) || track.Id.StartsWith("remote:", StringComparison.Ordinal)) return doc;
        try
        {
            var file = OffsetPath(track);
            if (File.Exists(file) && int.TryParse(File.ReadAllText(file), out var ms) && ms is >= -60000 and <= 60000)
                return doc with { OffsetMs = ms };
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        return doc;
    }

    internal void SaveLocalOffset(TrackItem track, int ms)
    {
        var file = OffsetPath(track);
        Directory.CreateDirectory(Path.GetDirectoryName(file)!);
        File.WriteAllText(file + ".new", ms.ToString());
        File.Move(file + ".new", file, true);
    }

    public sealed record VersionChoice(TrackItem Track, string Label);

    public async Task<IReadOnlyList<VersionChoice>> VersionsAsync(TrackItem current, CancellationToken ct)
    {
        var account = AccountGeneration;
        var path = $"/api/versions?title={Uri.EscapeDataString(current.Title)}&artist={Uri.EscapeDataString(current.ArtistName)}";
        using var doc = await GetClientV1Async(path, ct).ConfigureAwait(false);
        if (doc == null || !doc.RootElement.TryGetProperty("versions", out var versions) || versions.ValueKind != JsonValueKind.Array)
            throw new IOException("未能读取版本，请检查网络或服务端版本");
        var options = new List<VersionChoice>();
        foreach (var row in versions.EnumerateArray())
        {
            ct.ThrowIfCancellationRequested();
            if (account != AccountGeneration) throw new OperationCanceledException();
            if (GetStr(row, "error") is { Length: > 0 } || GetBool(row, "restricted") || GetBool(row, "vip") ||
                GetStr(row, "dead") is { Length: > 0 }) continue;
            var id = GetLong(row, "track_id");
            string key = id > 0 ? id.ToString() : GetStr(row, "online") ?? "";
            if (key.Length == 0 || key == current.Id || "online:" + key == current.Id) continue;
            var source = GetStr(row, "source") ?? (id > 0 ? "library" : "online");
            var origin = GetStr(row, "origin") ?? "";
            var display = id > 0 ? "曲库" : SourceNames.DisplayName(source, origin);
            var candidate = id > 0 ? await GetLocalTrackAsync(key, ct).ConfigureAwait(false) : null;
            var tech = row.TryGetProperty("tech", out var t) && t.ValueKind == JsonValueKind.Object ? t : row;
            var original = id > 0 ? HttpTrackFerryApiClient.DtsOriginalFormat(tech) : null;
            var track = candidate ?? (ParseClientTrack(row) with
            {
                Id = key, SourceKey = source, Origin = origin, SourceTag = display,
                Format = (original ?? GetStr(tech, "format")) is { } format && !format.Equals("wma", StringComparison.OrdinalIgnoreCase)
                    ? format : "", BitrateKbps = GetInt(tech, "kbps"), SampleRateHz = GetInt(tech, "sample_rate"),
                BitDepth = GetInt(tech, "bits"), AlbumId = ""
            });
            if (!track.CanPlay || track.IsByName) continue;
            var label = HasLocalDecoder && original != null ? original.ToUpperInvariant() : GetStr(tech, "label") ?? track.QualityBadge;
            options.Add(new(track, $"{display} · {track.ArtistName} · {track.AlbumTitle} · {label} · {TrackItem.FormatTime(track.Duration)}"));
        }
        return options;
    }
}
