using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Audio;

/// <summary>原件只能交给确认有解码器的引擎。打开后发生的错误仍然属于这次加载。</summary>
public interface IWmaAudioEngine
{
    bool HasLocalDecoder => false;
    Task<bool> CanPlayWmaAsync(CancellationToken ct);
    Task LoadWmaFileAsync(TrackItem track, string path, Action<WmaFailure> failed, CancellationToken ct);
}

public sealed record WmaFailure(bool DecodeError, TimeSpan Position);
public sealed class WmaDecodeException() : IOException("无法解码 WMA 原件。") { }

internal static class WmaAudio
{
    // 分轨和 DTS 在曲库里发布的是 MP3。不能通过歌名、扩展名或原始编码推断可取整轨。
    internal static bool IsLibraryWma(this TrackItem track) =>
        string.Equals(track.Format, "wma", StringComparison.OrdinalIgnoreCase) &&
        long.TryParse(track.Id, out var id) && id > 0 &&
        track.EffectiveSourceKey is "library" or "feiniu" && track.Origin is "" or "feiniu" or "files";

    internal static bool Original(string address) =>
        address.EndsWith(".wma", StringComparison.OrdinalIgnoreCase) ||
        (Uri.TryCreate(address, UriKind.Absolute, out var uri) && uri.Query.TrimStart('?').Split('&').Contains("wma=original"));

    internal static bool IsAsf(ReadOnlySpan<byte> header) =>
        header.StartsWith<byte>([0x30, 0x26, 0xb2, 0x75, 0x8e, 0x66, 0xcf, 0x11,
                           0xa6, 0xd9, 0x00, 0xaa, 0x00, 0x62, 0xce, 0x6c]);
}
