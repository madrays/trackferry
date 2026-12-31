namespace TrackFerry.CoreBridge.Models;

public enum PreloadNetwork { Off, Unmetered, All }
public enum PreloadConnection { Unknown, Unmetered, Metered, Restricted, Offline }

/// <summary>只影响本机下一首的额外流量，和播放音质、永久下载各自独立。</summary>
public sealed record PreloadOptions(PreloadNetwork Network = PreloadNetwork.Unmetered, bool Weak = false, int LimitMb = 64)
{
    public PreloadOptions Sanitized() => this with
    {
        Network = Enum.IsDefined(Network) ? Network : PreloadNetwork.Unmetered,
        LimitMb = LimitMb is 32 or 128 ? LimitMb : 64
    };

    internal bool Allows(PreloadConnection connection, bool losslessRestricted) => connection switch
    {
        PreloadConnection.Unmetered => Network is PreloadNetwork.Unmetered or PreloadNetwork.All,
        PreloadConnection.Metered or PreloadConnection.Unknown => Network == PreloadNetwork.All && !losslessRestricted,
        _ => false
    };
}
