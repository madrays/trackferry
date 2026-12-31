using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task MissingTrackStopsOnceAtEndAndCanRetryAfterReconnect(bool wma)
    {
        using var s = new Scene();
        var missing = wma ? Wma : Next;
        s.Store.PlaybackMode = PlaybackMode.RepeatAll;
        await s.Store.PlayQueueAsync([First, missing, Third]);
        s.Tick(5);
        await s.Routes.EvaluateRouteAsync();
        var reported = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var notices = new List<string>();
        s.Store.OfflinePlaybackUnavailable += hint => { notices.Add(hint); reported.TrySetResult(); };
        s.Audio.End();
        await reported.Task.WaitAsync(TimeSpan.FromSeconds(5));
        s.Tick(1);
        Assert.Equal(s.Store.StatusBanner, Assert.Single(notices));
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.Equal(missing, s.Store.CurrentTrack);
        Assert.False(s.Store.IsPlaying || s.Store.IsSwitchingTrack || s.Store.IsBuffering || s.Audio.Running);
        Assert.Single(s.Audio.Opened);
        Assert.Equal(First.Id, Assert.Single(s.History));
        Assert.Empty(s.Http.WmaRequests);
        Assert.Equal(1, s.Http.Streams);

        s.Repo.ConfigureServer(s.Config, new(NetworkRouteKind.LanDirect, Root, 0, 1, ""));
        await s.Store.TogglePlayPauseAsync();
        Assert.True(s.Audio.Running);
        Assert.Equal(missing, s.Store.CurrentTrack);
        Assert.False(s.Store.ShowingOfflineHint);
        Assert.Single(notices);
        Assert.Equal(2, s.Audio.Starts);
    }

    [Fact]
    public async Task OnlyTheDemoRepositorySuppliesSynthSourcesEvenOnTheSameEmptyRoute()
    {
        using var s = new Scene();
        s.Routes.EnterSandboxOfflineMode();
        Assert.False(NativeAudioEngine.IsSandboxUri(""));
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(First, AudioQuality.Original));
        await s.Store.PlayQueueAsync([First]);
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.Empty(s.Audio.Opened);
        Assert.StartsWith("Failed", (await s.Repo.EnqueueDownloadAsync(First, AudioQuality.Original)).Status);
        Assert.Equal(0, s.Http.Downloads);

        await s.Store.ResetAccountAsync();
        var demo = new SandboxMusicRepository();
        s.Store.SwitchRepository(demo, s.Routes);
        await s.Store.PlayQueueAsync(await demo.GetLibraryTracksAsync());
        Assert.True(NativeAudioEngine.IsSandboxUri(Assert.Single(s.Audio.Opened)));
        Assert.True(s.Audio.Running);
    }

    [Fact]
    public async Task RestoreUsesCompleteStreamCacheButRejectsAnotherVersionAndPartialFiles()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First]);
        var uri = Assert.Single(s.Audio.Opened);
        var file = Path.Combine(s.Repo.StreamCacheDirectory, s.Cache.StreamKey(First, uri) + ".flac");
        var saved = s.Store.CaptureSessionSnapshot()! with { Playing = true, Position = 12 };
        await s.Routes.EvaluateRouteAsync();
        await s.Store.RestoreAfterUpdateAsync(saved);
        Assert.Equal(file, s.Audio.Opened.Last());
        Assert.Equal(12, s.Audio.At);
        Assert.True(s.Audio.Running);
        await s.Store.PlayQueueAsync([First with { MediaRevision = "v2" }]);
        Assert.True(s.Store.ShowingOfflineHint);
        File.Move(file, file + ".part");
        await s.Store.RestoreAfterUpdateAsync(saved with { Playing = false });
        await s.Store.TogglePlayPauseAsync();
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.False(s.Audio.Running);
        Assert.Equal(2, s.Audio.Opened.Count);
        Assert.Equal(1, s.Http.Streams);
    }

    [Fact]
    public async Task BackgroundMissLeavesTheRemoteViewAloneAndStopsTheSavedQueue()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        var local = s.Store.ActiveOutputTarget;
        await s.Store.SelectOutputTargetAsync(new("tv", "演示电视", OutputTargetKind.AndroidTv, "", true, false));
        var remote = s.Store.StatusBanner;
        await s.Routes.EvaluateRouteAsync();
        s.Audio.End();
        Assert.Equal(remote, s.Store.StatusBanner);
        await s.Store.SelectOutputTargetAsync(local);
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.False(s.Store.IsPlaying);
        Assert.Single(s.Audio.Opened);
        await s.Store.TogglePlayPauseAsync();
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.False(s.Audio.Running);
    }

    [Fact]
    public async Task RejectedPreloadDoesNotOpenAnEmptySourceOffline()
    {
        using var s = new Scene();
        await s.Ready();
        await s.Routes.EvaluateRouteAsync();
        s.Audio.RejectNextFile = true;
        await s.Store.NextAsync(isManual: false);
        Assert.Equal(2, s.Audio.Opened.Count);
        Assert.True(PlaybackCache.IsTemporary(s.Audio.Opened.Last()));
        Assert.False(s.Audio.Running);
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.Equal((0L, 0L), s.Cache.Usage);
    }
}
