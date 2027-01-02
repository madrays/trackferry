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
    [InlineData("dts-wav")]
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

    [Theory]
    [InlineData("dts", true)]
    [InlineData("dts-wav", false)]
    public async Task DtsFallbackNeverSatisfiesAnOriginalDownloadOrPreload(string format, bool marked)
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        var song = First with { Format = format, MediaRevision = "one" };
        var uri = await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original);
        var key = s.Cache.StreamKey(song, uri);
        var fallback = true;
        s.Http.Intercept = request =>
        {
            Assert.Contains("originals=" + format, request.RequestUri!.Query);
            var data = Bytes();
            if (fallback) "ID3"u8.CopyTo(data);
            else if (format == "dts-wav") "RIFF....WAVE"u8.CopyTo(data);
            else new byte[] { 0x7f, 0xfe, 0x80, 1 }.CopyTo(data, 0);
            var reply = new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new ByteArrayContent(data) };
            if (marked) reply.Headers.Add("X-TrackFerry-DTS-Fallback", fallback ? "1" : "0");
            reply.Headers.Add(Check, "demo:7");
            reply.Content.Headers.ContentType = new(fallback ? "audio/mpeg" : "audio/vnd.dts");
            return Task.FromResult(reply);
        };
        var failed = await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original);
        Assert.NotEqual("Completed", failed.Status);
        Assert.Null(await s.Repo.PreloadAudioAsync(song, uri, "demo:7", key, 8192, false, _ => { }, default));
        Assert.Null(await s.Repo.DownloadAuthenticatedAudioToFileAsync(uri,
            Path.Combine(s.Repo.StreamCacheDirectory, key), null));
        Assert.Null(s.Cache.FindStreamFile(key));
        Assert.Equal(uri, await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original));
        fallback = false;
        var retry = await s.Repo.RetryDownloadAsync(Assert.Single(s.Repo.FailedDownloads()));
        Assert.Equal("Completed", retry.Status);
        var file = await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original);
        Assert.EndsWith(format == "dts" ? ".dts" : ".wav", file);
        Assert.True(File.Exists(file));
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
    [Fact]
    public async Task UncachedOriginal404StopsPreviousOutput()
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        await s.Store.PlayQueueAsync([First, Next with { Format = "ape" }]);
        Assert.True(s.Audio.Running);
        s.Http.StreamReply = () => new HttpResponseMessage(System.Net.HttpStatusCode.NotFound);
        s.Audio.OpeningStream = () => throw new HttpRequestException("404", null, System.Net.HttpStatusCode.NotFound);
        await s.Store.NextAsync();
        Assert.False(s.Store.IsPlaying);
        Assert.False(s.Audio.Running);
        Assert.Equal(2, s.Audio.Opened.Count);
    }

    [Fact]
    public async Task MissingLibrarySkipsPinnedOriginalButReusesItWhenRestored()
    {
        using var s = new Scene();
        var song = First with { Format = "ape" };
        s.Audio.HasLocalDecoder = true;
        s.Http.Intercept = request =>
        {
            if (!request.RequestUri!.AbsolutePath.Contains("/download/")) return null;
            var bytes = Bytes();
            "MAC "u8.CopyTo(bytes);
            var response = new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new ByteArrayContent(bytes) };
            response.Content.Headers.ContentType = new("audio/x-ape");
            return Task.FromResult(response);
        };
        Assert.Equal("Completed", (await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original)).Status);
        s.Audio.HasLocalDecoder = false;
        await s.Store.PlayQueueAsync([song]);
        Assert.StartsWith(Root, Assert.Single(s.Audio.Opened));
        Assert.DoesNotContain("originals", s.Audio.Opened[0]);
        s.Audio.HasLocalDecoder = true;
        Assert.EndsWith(".ape", await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original));
    }

    [Fact]
    public async Task ADownloadedOriginalAndCompatibilityCopyKeepSeparateKeysAcrossDecoderChanges()
    {
        using var s = new Scene();
        var song = Next with { Format = "APE" };
        s.Http.Intercept = request =>
        {
            if (!request.RequestUri!.AbsolutePath.Contains("/download/")) return null;
            var direct = request.RequestUri.Query.Contains("originals=ape");
            var bytes = Bytes();
            (direct ? "MAC "u8 : "ID3 "u8).CopyTo(bytes);
            var result = new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new ByteArrayContent(bytes) };
            result.Content.Headers.ContentType = new(direct ? "audio/x-ape" : "audio/mpeg");
            return Task.FromResult(result);
        };
        var mp3 = await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original);
        s.Audio.HasLocalDecoder = true;
        var original = await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original);
        Assert.Equal("Completed", mp3.Status);
        Assert.Equal("Completed", original.Status);
        Assert.NotEqual(mp3.DownloadKey, original.DownloadKey);
        await s.Routes.EvaluateRouteAsync();
        Assert.EndsWith(".ape", await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original));
        Assert.EndsWith(".mp3", s.Repo.CompatibilityStream(song));
        s.Audio.HasLocalDecoder = false;
        Assert.EndsWith(".mp3", await s.Repo.ResolveStreamUriAsync(song, AudioQuality.Original));
        Assert.Equal(2, (await s.Repo.GetDownloadTasksAsync()).Count);
    }

    [Fact]
    public async Task PausingWhileTheReplacementLoadsPreventsTheFirstWrite()
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        await s.Store.PlayQueueAsync([First with { Format = "ape" }]);
        var pending = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Audio.OpeningStream = () => { entered.SetResult(); return pending.Task; };
        s.Audio.DecodeFailed = true;
        s.Audio.Running = false;
        s.Audio.AutoStartLoads = true;
        s.Tick(22);
        await entered.Task.WaitAsync(TimeSpan.FromSeconds(3));
        await s.Store.TogglePlayPauseAsync();
        Assert.False(s.Store.IsPlaying);
        s.Audio.Applied = new(TaskCreationOptions.RunContinuationsAsynchronously);
        pending.SetResult();
        await s.Audio.Applied.Task.WaitAsync(TimeSpan.FromSeconds(3));
        Assert.Equal(22, s.Audio.At);
        Assert.Equal(0, s.Audio.AutomaticWrites);
        Assert.False(s.Audio.Running);
    }

    [Fact]
    public async Task CompatibilitySavedByOldClientReportsActualMp3()
    {
        using var s = new Scene();
        var song = First with { Format = "ape" };
        s.Http.Intercept = request => !request.RequestUri!.AbsolutePath.Contains("/download/") ? null :
            Task.FromResult(WmaResponse(request.RequestUri));
        Assert.Equal("Completed", (await s.Repo.EnqueueDownloadAsync(song, AudioQuality.Original)).Status);
        s.Audio.HasLocalDecoder = true;
        await s.Store.PlayQueueAsync([song]);
        Assert.EndsWith(".mp3", Assert.Single(s.Audio.Opened));
        Assert.Equal("MP3", s.Store.CurrentQuality);
    }
    [Fact]
    public async Task NoAudioOnCompatibilityShowsServerReasonAndStops()
    {
        using var s = new Scene();
        var reason = "来源没有提供可转换的文件";
        s.Http.StreamReply = () => new HttpResponseMessage(System.Net.HttpStatusCode.BadGateway)
        {
            Content = new StringContent(System.Text.Json.JsonSerializer.Serialize(new { error = "no_audio", message = reason }),
                System.Text.Encoding.UTF8, "application/json")
        };
        await s.Store.PlayQueueAsync([First with { Format = "ape" }]);
        Assert.Equal(reason, s.Store.StatusBanner);
        Assert.False(s.Audio.Running);
        Assert.Single(s.Audio.Opened);
    }

    [Fact]
    public async Task FeiniuDtsDetailsFollowTheDecodedFileAndTheCompatibilityCopy()
    {
        using var api = new SettingsSafetyTests.LocalApi(path => path == "/api/tech" ? (200, """
            {"format":"mp3","kbps":320,"label":"MP3 320k","known":true,"dts":true,"origin":"feiniu","original_format":"dts-wav"}
            """) : (200, "{}"));
        using var s = new Scene(api: api.Client);
        s.Audio.HasLocalDecoder = true;
        var loaded = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Store.CurrentTechChanged += (_, tech) => { if (tech != null) loaded.TrySetResult(); };
        await s.Store.PlayQueueAsync([First with { Format = "dts-wav" }]);
        await loaded.Task.WaitAsync(TimeSpan.FromSeconds(5));
        s.Audio.SelectedCodec = 3;
        s.Tick(2);
        Assert.Equal("dts-wav", s.Store.CurrentTech?.Format);
        Assert.Equal(0, s.Store.CurrentTech?.Kbps);
        s.Audio.SelectedCodec = 1;
        s.Tick(3);
        Assert.Equal("mp3", s.Store.CurrentTech?.Format);
        Assert.Equal(320, s.Store.CurrentTech?.Kbps);
    }

    [Fact]
    public async Task ChangingCodecOnTheSameEntryOverridesTheOriginalLibraryFormat()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First]);
        s.Audio.SelectedCodec = 1;
        s.Tick(3);
        Assert.Equal("MP3", s.Store.QualityFor(First));
        s.Audio.SelectedCodec = 2;
        s.Tick(4);
        Assert.Equal("AAC", s.Store.QualityFor(First));
        s.Audio.SelectedCodec = 3;
        s.Tick(5);
        Assert.Equal("DTS", s.Store.QualityFor(First));
        s.Audio.SelectedCodec = 0;
        s.Tick(6);
        Assert.Equal(First.QualityBadge, s.Store.QualityFor(First));
    }
}
