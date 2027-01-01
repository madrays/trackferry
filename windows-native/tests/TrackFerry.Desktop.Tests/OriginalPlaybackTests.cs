using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData("ape")]
    [InlineData("wv")]
    [InlineData("aif")]
    [InlineData("aiff")]
    [InlineData("dsf")]
    [InlineData("dff")]
    [InlineData("tta")]
    [InlineData("tak")]
    [InlineData("mpc")]
    [InlineData("opus")]
    [InlineData("dts")]
    public async Task OnlyAnInstalledDecoderRequestsThisOriginal(string format)
    {
        using var s = new Scene();
        var song = First with { Format = format.ToUpperInvariant() };
        var before = await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original);
        Assert.DoesNotContain("originals=", before);
        s.Audio.HasLocalDecoder = true;
        var after = await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original);
        Assert.Contains("originals=" + format, after);
        Assert.NotEqual(s.Cache.StreamKey(song, before), s.Cache.StreamKey(song, after));
        Assert.DoesNotContain("originals=", await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Low128));
        Assert.DoesNotContain("originals=", await s.Repo.ResolveStreamUriAsync(First, AudioQuality.Original));
    }

    [Fact]
    public async Task BundledWmaCanPrepareAndPlayInTheSameEngine()
    {
        using var s = new Scene(seamless: true);
        var player = (SeamPlayer)s.Audio;
        player.HasLocalDecoder = player.WmaSupported = true;
        await s.Ready(Wma);
        Assert.Contains("wma=original", Assert.Single(s.Http.Requests).Query);
        Assert.EndsWith(".wma", player.Upcoming!.Path);
        player.Cross();
        s.Store.SyncFromClock();
        Assert.Equal(Wma, s.Store.CurrentTrack);
        Assert.Empty(player.WmaFailures);
        Assert.Single(player.Opened);
    }

    [Fact]
    public async Task DownloadedOriginalStaysAvailableOfflineWithoutAnotherStreamRequest()
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        var song = First with { Format = "ape", MediaRevision = "1" };
        s.Http.Intercept = request =>
        {
            if (!request.RequestUri!.AbsolutePath.Contains("/download/")) return null;
            Assert.Contains("originals=ape", request.RequestUri.Query);
            var data = Bytes();
            "MAC "u8.CopyTo(data);
            var result = new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new ByteArrayContent(data) };
            result.Content.Headers.ContentType = new("audio/x-ape");
            return Task.FromResult(result);
        };
        var download = await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original);
        Assert.Equal("Completed", download.Status);
        await s.Routes.EvaluateRouteAsync();
        Assert.Equal(NetworkRouteKind.Disconnected, s.Routes.CurrentRoute);
        await s.Store.PlayQueueAsync([song]);
        Assert.EndsWith(".ape", Assert.Single(s.Audio.Opened));
        Assert.Equal(0, s.Http.Streams);
    }

    [Fact]
    public async Task OriginalOpeningFailureUsesOneCompatibilityRequestAndKeepsTheResumePosition()
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        s.Audio.OpeningStream = () => s.Audio.Opened.Count == 1 ? throw new OriginalDecodeException() : Task.CompletedTask;
        await s.Store.PlayQueueAsync([First with { Format = "APE" }], startPosition: TimeSpan.FromSeconds(29));
        Assert.Equal(2, s.Audio.Opened.Count);
        Assert.Contains("originals=ape", s.Audio.Opened[0]);
        Assert.DoesNotContain("originals", s.Audio.Opened[1]);
        Assert.Equal(29, s.Audio.At);
        Assert.Equal("MP3", s.Store.CurrentQuality);
        Assert.Equal(1, s.Audio.Starts);
    }

    [Fact]
    public async Task PreloadedOriginalCanFailAfterHandoffWithoutSkippingOrDuplicatingHistory()
    {
        using var s = new Scene(seamless: true);
        var player = (SeamPlayer)s.Audio;
        player.HasLocalDecoder = true;
        s.Http.Reply = _ =>
        {
            var result = Audio();
            var data = Bytes();
            "MAC "u8.CopyTo(data);
            result.Content = new ByteArrayContent(data);
            result.Content.Headers.ContentRange = new(0, 4095, 4096);
            result.Content.Headers.ContentType = new("audio/x-ape");
            return Task.FromResult(result);
        };
        var song = Next with { Format = "APE" };
        await s.Ready(song);
        Assert.Contains("originals=ape", Assert.Single(s.Http.Requests).Query);
        Assert.EndsWith(".ape", player.Upcoming!.Path);
        player.Cross();
        s.Store.SyncFromClock();
        player.Resumed = new(TaskCreationOptions.RunContinuationsAsynchronously);
        player.DecodeFailed = true;
        s.Tick(31);
        s.Tick(31);
        await player.Resumed.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(31, player.At);
        Assert.Equal(song, s.Store.CurrentTrack);
        Assert.Equal(2, player.Opened.Count);
        Assert.DoesNotContain("originals", player.Opened.Last());
        Assert.Equal([First.Id, song.Id], s.History);
    }
}
