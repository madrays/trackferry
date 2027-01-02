using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Audio;

internal sealed class OriginalDecodeException() : IOException("无法解码这首歌的原件。");

internal sealed class AudioUnavailableException(string message) : IOException(message)
{
    internal static async Task CheckAsync(HttpResponseMessage response, CancellationToken ct)
    {
        var data = new byte[8193];
        await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        var size = await stream.ReadAtLeastAsync(data, data.Length, false, ct).ConfigureAwait(false);
        if (size == data.Length) return;
        using var body = System.Text.Json.JsonDocument.Parse(data.AsMemory(0, size));
        var root = body.RootElement;
        if (root.TryGetProperty("error", out var error) && error.GetString() == "no_audio" &&
            root.TryGetProperty("message", out var message) && message.GetString()?.Trim() is { Length: > 0 and <= 300 } text &&
            !text.Any(char.IsControl)) throw new AudioUnavailableException(text);
    }
}

public static class OriginalAudio
{
    internal static string? ExtendedFormat(this TrackItem track)
    {
        if (!long.TryParse(track.Id, out var id) || id <= 0) return null;
        return track.Format?.ToLowerInvariant() switch
        {
            "ape" or "wv" or "aif" or "aiff" or "opus" or "dsf" or "dff" or "mpc" or "tta" or "tak" or "dts" or "dts-wav"
                => track.Format.ToLowerInvariant(),
            "wma" when track.IsLibraryWma() => "wma",
            _ => null
        };
    }

    internal static bool IsOriginal(this TrackItem track, string uri)
    {
        if (track.ExtendedFormat() is not { } format) return false;
        if (!Uri.TryCreate(uri, UriKind.Absolute, out var address) || address.IsFile)
            return Path.GetExtension(uri).ToLowerInvariant() is not (".mp3" or ".aac");
        return address.Query.TrimStart('?').Split('&').Contains(format == "wma" ? "wma=original" : "originals=" + format);
    }

    public static string? Extension(ReadOnlySpan<byte> head)
    {
        if (head.Length < 12) return null;
        if (head.StartsWith("MAC "u8)) return ".ape";
        if (head.StartsWith("wvpk"u8)) return ".wv";
        if (head.StartsWith("FORM"u8) && (head[8..].StartsWith("AIFF"u8) || head[8..].StartsWith("AIFC"u8))) return ".aiff";
        if (head.StartsWith("DSD "u8)) return ".dsf";
        if (head.StartsWith("FRM8"u8) && head[12..].StartsWith("DSD "u8)) return ".dff";
        if (head.StartsWith("tBaK"u8)) return ".tak";
        if (head.StartsWith("TTA1"u8)) return ".tta";
        if (head.StartsWith("MPCK"u8) || head.StartsWith("MP+"u8)) return ".mpc";
        if (head.StartsWith<byte>([0x7f, 0xfe, 0x80, 0x01]) || head.StartsWith<byte>([0xfe, 0x7f, 0x01, 0x80]) ||
            head.StartsWith<byte>([0x1f, 0xff, 0xe8, 0]) || head.StartsWith<byte>([0xff, 0x1f, 0, 0xe8])) return ".dts";
        if (WmaAudio.IsAsf(head)) return ".wma";
        return null;
    }

    internal static bool IsExtension(string ext) =>
        ext is ".ape" or ".wv" or ".aif" or ".aiff" or ".dsf" or ".dff" or ".mpc" or ".tta" or ".tak" or ".dts";
}
