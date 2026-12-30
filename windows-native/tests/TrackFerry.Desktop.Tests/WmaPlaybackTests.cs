using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    private static TrackItem Wma => Next with { Format = "wma", Origin = "feiniu", MediaRevision = "first" };

    // 只有容器头和填充，用假播放器分别模拟打开、解码和网络错误。
    private static HttpResponseMessage WmaResponse(Uri uri)
    {
        var original = uri.Query.Contains("wma=original", StringComparison.Ordinal);
        var bytes = new byte[4096];
        if (original) new Guid("75b22630-668e-11cf-a6d9-00aa0062ce6c").TryWriteBytes(bytes);
        else "ID3"u8.CopyTo(bytes);
        var response = new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(bytes) };
        response.Headers.Add(Check, "1");
        response.Content.Headers.ContentType = new(original ? "audio/x-ms-wma" : "audio/mpeg");
        response.Content.Headers.ContentLength = bytes.Length;
        return response;
    }

    [Theory]
    [InlineData(true, AudioQuality.Original, "original", "original", ".wma")]
    [InlineData(false, AudioQuality.Original, "original", "mp3", ".mp3")]
    [InlineData(true, AudioQuality.High320, "320", "mp3", ".mp3")]
    [InlineData(true, AudioQuality.Standard192, "192", "mp3", ".mp3")]
    [InlineData(true, AudioQuality.Low128, "128", "mp3", ".mp3")]
    public async Task WmaUsesOneRepresentationForPreloadAndPlayback(bool capable, AudioQuality quality,
        string rate, string representation, string extension)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = capable;
        s.Repo.ConfigureServer(s.Config with { LanQuality = quality });
        var stream = await s.Repo.ResolveStreamUriAsync(Wma, quality);
        Assert.Equal($"{Root}/api/client/v1/stream/202?quality={rate}&wma={representation}", stream);
        await s.Ready(Wma);
        var query = "?track=202" + (quality == AudioQuality.Original ? "" : "&kbps=" + rate);
        Assert.Equal(query + "&wma=" + representation, Assert.Single(s.Http.Requests).Query);
        await s.Store.NextAsync();
        var file = s.Audio.Opened.Last();
        Assert.True(PlaybackCache.IsTemporary(file));
        Assert.Equal(extension, Path.GetExtension(file));
        Assert.Equal("/api/here/audio", Assert.Single(s.Http.WmaRequests).AbsolutePath);
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        await s.Store.StopAsync();
        Assert.False(File.Exists(file));
    }

    [Fact]
    public async Task FolderWmaPreloadsTheSameOriginalFromSyncAndMirrorButNotFromPointers()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        var item = Next with { Format = "wma" };
        var synced = CoreMusicRepository.WithWmaMetadata(item, JsonSerializer.SerializeToElement(
            new { id = 202, format = "wma", source_kind = "files", folder_rel = "晨雾.WMA", media_version = "v3" }));
        var mirrorRow = JsonSerializer.SerializeToElement(
            new { id = "202", codec = "wma", source_kind = "files", folder_rel = "晨雾.WMA", media_version = "v3" });
        var mirrored = CoreMusicRepository.WithWmaMetadata(item, mirrorRow, fromMirror: true);
        Assert.False(CoreMusicRepository.WithWmaMetadata(item, mirrorRow).IsLibraryWma());
        Assert.False(CoreMusicRepository.WithWmaMetadata(item, JsonSerializer.SerializeToElement(
            new { id = "202", codec = "wma", source_kind = "files", folder_rel = "整轨.wma" }), fromMirror: true).IsLibraryWma());
        Assert.Equal(synced, mirrored);
        Assert.EndsWith("&wma=original", await s.Repo.ResolveStreamUriAsync(synced, AudioQuality.Original));
        await s.Ready(mirrored);
        Assert.Equal("?track=202&wma=original", Assert.Single(s.Http.Requests).Query);
        await s.Store.NextAsync();
        Assert.EndsWith(".wma", s.Audio.Opened.Last());
        Assert.Single(s.Http.WmaRequests);
        foreach (var row in new[] {
            JsonSerializer.SerializeToElement(new { id = 202, format = "wma", source_kind = "files", folder_rel = "现场/溪水.wma.STRM" }),
            JsonSerializer.SerializeToElement(new { id = 202, format = "wma", path = "溪水.strm" }),
            JsonSerializer.SerializeToElement(new { id = 202, codec = "wma", source_kind = "files", folder_rel = "整轨.wma" }),
            JsonSerializer.SerializeToElement(new { id = 202, format = "wma", source_kind = "files", cue = true })
        })
            Assert.False(CoreMusicRepository.WithWmaMetadata(item, row).IsLibraryWma());
    }

    [Fact]
    public async Task OnlyOrdinaryLibraryWmaNegotiatesAndWeakNetworkKeepsLowerRate()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        foreach (var other in new[] { Next, Wma with { Format = "mp3" }, Wma with { Format = "dts" },
                     Wma with { Format = "" }, Wma with { Id = "online:demo:202" }, Wma with { Origin = "server" } })
            Assert.DoesNotContain("wma=", await s.Repo.ResolveStreamUriAsync(other, AudioQuality.Original));
        s.Routes.IsWeakNetworkSimulated = true;
        Assert.EndsWith("?quality=128&wma=mp3", await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
    }

    [Fact]
    public async Task WmaDoesNotBypassMeteredPolicyAndIsNotCountedAsLossless()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        s.Network = PreloadConnection.Metered;
        await s.Store.PlayQueueAsync([First, Wma]);
        s.Stable();
        await s.Cache.Pending;
        Assert.Empty(s.Http.WmaRequests);
        s.Configure(new(PreloadNetwork.All));
        s.Tick(125);
        await s.Cache.Pending;
        Assert.Equal(4096L, s.Cache.Usage.PendingBytes);
        Assert.Equal("?track=202&wma=original", Assert.Single(s.Http.Requests).Query);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task DisconnectedWmaNeedsACompleteOwnedFileAndStillRequiresTheDecoder(bool permanent)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        if (permanent) await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        else await s.Ready(Wma);
        await s.Routes.EvaluateRouteAsync();
        await s.Store.PlayQueueAsync([Wma, Third]);
        Assert.True(s.Store.IsPlaying);
        Assert.EndsWith(".wma", s.Audio.Opened.Last());
        s.Audio.WmaSupported = false;
        await s.Store.PlayQueueIndexAsync(0);
        Assert.False(s.Store.IsPlaying);
        Assert.Single(s.Http.WmaRequests);
    }

    [Fact]
    public async Task WmaDownloadRetainsTheOriginalButOnlyTheMatchingOwnerAndRevisionMayPlayIt()
    {
        using var s = new Scene();
        var result = await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        Assert.Equal("Completed", result.Status);
        var download = Assert.Single(s.Http.WmaRequests);
        Assert.Equal("/api/client/v1/download/202", download.AbsolutePath);
        Assert.Contains("wma=original", download.Query);
        Assert.EndsWith("wma=mp3", await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
        s.Audio.WmaSupported = true;
        var local = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        Assert.EndsWith(".wma", local);
        Assert.True(File.Exists(local));
        Assert.EndsWith("wma=mp3", await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Low128));
        Assert.EndsWith("wma=original", await s.Repo.ResolveStreamUriAsync(Wma with { MediaRevision = "second" }, AudioQuality.Original));
        Assert.StartsWith(Root, await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Original));
        s.Cache.Bind("demo:8");
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        Assert.StartsWith(Root, await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
        s.Cache.Bind("demo:7");
        Assert.Single(await s.Repo.GetDownloadTasksAsync());
        s.Repo.ConfigureServer(s.Config with { ServerId = "another" }, new(NetworkRouteKind.LanDirect, Root, 0, 1, ""));
        s.Cache.Bind("demo:7");
        Assert.StartsWith(Root, await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
    }

    [Fact]
    public async Task CompatibilityBytesDoNotBecomeAnOriginalDownload()
    {
        using var s = new Scene();
        s.Http.WmaReply = _ => WmaResponse(new Uri(Root + "?wma=mp3"));
        var download = await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        Assert.StartsWith("Failed", download.Status);
        s.Audio.WmaSupported = true;
        Assert.StartsWith(Root, await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
    }

    [Theory]
    [InlineData("preload")]
    [InlineData("download")]
    [InlineData("stream")]
    public async Task ExplicitWmaDecodeFailureTakesOneNewMp3StreamAndKeepsTheSameQueueItem(string source)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        if (source == "download") await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        if (source == "preload") await s.Ready(Wma);
        s.Audio.OpenWma = path => { if (path.EndsWith(".wma")) throw new WmaDecodeException(); };
        await s.Store.PlayQueueAsync([First, Wma, Third], 1, startPosition: TimeSpan.FromSeconds(17));
        Assert.Equal(Wma, s.Store.CurrentTrack);
        Assert.Equal(1, s.Store.CurrentQueueIndex);
        Assert.Equal(17d, s.Audio.At);
        Assert.EndsWith(".wma", s.Audio.Opened[^2]);
        Assert.EndsWith(".mp3", s.Audio.Opened[^1]);
        Assert.Equal("MP3", s.Store.QualityFor(Wma));
        var fallback = Assert.Single(s.Http.WmaRequests.Where(uri => uri.Query.Contains("wma=mp3")));
        Assert.Equal("/api/client/v1/stream/202", fallback.AbsolutePath);
        Assert.Equal(2, s.Http.WmaRequests.Count);
        Assert.Equal(source == "preload" ? 2 : 1, s.Audio.Starts);
        s.Tick(18);
        s.Tick(19);
        Assert.Single(s.History.Where(id => id == Wma.Id));
        if (source == "download") Assert.True(File.Exists(s.Audio.Opened[^2]));
    }

    [Fact]
    public async Task LateDecodeFailureDoesNotDoubleCountOrChangeTheNextSong()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        await s.Store.PlayQueueAsync([Wma, Third]);
        s.Tick(12);
        var failure = Assert.Single(s.Audio.WmaFailures);
        var resumed = s.Audio.Resumed = new(TaskCreationOptions.RunContinuationsAsynchronously);
        failure(new(true, TimeSpan.FromSeconds(12)));
        failure(new(true, TimeSpan.Zero));
        await resumed.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(12d, s.Audio.At);
        s.Tick(13);
        Assert.Equal(Wma.Id, Assert.Single(s.History));
        await s.Store.NextAsync();
        failure(new(true, TimeSpan.Zero));
        Assert.Equal(Third, s.Store.CurrentTrack);
        Assert.Equal(2, s.Http.WmaRequests.Count);
    }

    [Fact]
    public async Task ImmediateFailureCallbackAndRepeatedNotificationDoNotReopenTheSameRepresentation()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        s.Audio.OpenWma = path =>
        {
            if (!path.EndsWith(".wma")) return;
            var report = s.Audio.WmaFailures.Last();
            report(new(true, TimeSpan.Zero));
            report(new(true, TimeSpan.Zero));
        };
        await s.Store.PlayQueueAsync([Wma, Third]);
        Assert.Equal(2, s.Http.WmaRequests.Count);
        Assert.EndsWith(".mp3", s.Audio.Opened.Last());
        Assert.Equal(1, s.Audio.Starts);
    }

    [Fact]
    public async Task AStaleWmaFailureCannotFetchForAnotherAccount()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        await s.Store.PlayQueueAsync([Wma, Third]);
        var failure = Assert.Single(s.Audio.WmaFailures);
        s.Cache.Bind("demo:8");
        failure(new(true, TimeSpan.Zero));
        Assert.Single(s.Http.WmaRequests);
        Assert.Single(s.Audio.Opened);
    }

    [Theory]
    [InlineData("network")]
    [InlineData("bad-body")]
    [InlineData("wrong-type")]
    [InlineData("truncated")]
    [InlineData("device")]
    [InlineData("failed-mp3")]
    [InlineData("mp3-is-original")]
    [InlineData("disconnected")]
    public async Task FailedWmaPlaybackNeverStartsSyntheticAudioOrRetriesTransportErrors(string reason)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        if (reason == "disconnected") await s.Routes.EvaluateRouteAsync();
        s.Http.WmaReply = uri =>
        {
            if (reason == "network" || reason == "failed-mp3" && uri.Query.Contains("wma=mp3"))
                return new(HttpStatusCode.ServiceUnavailable);
            if (reason == "mp3-is-original") return WmaResponse(new Uri(Root + "?wma=original"));
            var response = WmaResponse(uri);
            if (reason == "bad-body") response.Content = new ByteArrayContent(new byte[4096]);
            if (reason == "bad-body") response.Content.Headers.ContentType = new("audio/x-ms-wma");
            if (reason == "wrong-type") response.Content.Headers.ContentType = new("audio/mpeg");
            if (reason == "truncated") response.Content.Headers.ContentLength = 8192;
            return response;
        };
        s.Audio.OpenWma = path =>
        {
            if (reason == "device") throw new IOException();
            if (reason is "failed-mp3" or "mp3-is-original") throw new WmaDecodeException();
        };
        await s.Store.PlayQueueAsync([Wma, Third]);
        s.Tick(1);
        Assert.False(s.Store.IsPlaying);
        Assert.Equal(0, s.Audio.Starts);
        Assert.Empty(s.History);
        Assert.Equal(reason == "disconnected" ? 0 : reason is "failed-mp3" or "mp3-is-original" ? 2 : 1, s.Http.WmaRequests.Count);
    }

    [Fact]
    public async Task PreloadedOriginalAndCachedMp3CannotBeConfused()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        await s.Ready(Wma);
        var original = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        s.Audio.WmaSupported = false;
        var mp3 = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        Assert.NotEqual(s.Cache.StreamKey(Wma, original), s.Cache.StreamKey(Wma, mp3));
        await s.Store.NextAsync();
        Assert.EndsWith(".mp3", s.Audio.Opened.Last());
        Assert.Empty(Directory.EnumerateFiles(s.Repo.StreamCacheDirectory, "next-*"));
        await s.Store.PlayQueueIndexAsync(1);
        Assert.Equal(2, s.Http.WmaRequests.Count);
        s.Cache.Bind("demo:8");
        await s.Store.PlayQueueIndexAsync(1);
        Assert.Equal(3, s.Http.WmaRequests.Count);
    }
}
