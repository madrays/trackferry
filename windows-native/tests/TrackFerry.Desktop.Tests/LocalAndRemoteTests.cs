using System.Net;
using System.Reflection;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    private static readonly OutputTarget SourceSpeaker = new("a", "音箱 A", OutputTargetKind.XiaoAiSpeaker, "", true, false);
    private static readonly OutputTarget TargetTv = new("b", "电视 B", OutputTargetKind.AndroidTv, "", true, false);

    [Theory]
    [InlineData("confirm")]
    [InlineData("pause")]
    [InlineData("skip")]
    [InlineData("skip-while-pausing")]
    [InlineData("replace")]
    public async Task RemoteHandoffOnlyFollowsTheSourceDevice(string change)
    {
        using var s = new Scene();
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStoreTests.PlaybackStub>();
        var calls = (PlaybackStoreTests.PlaybackStub)api;
        calls.Snapshot = new(true, Third.Title, Third.ArtistName, true, 12000, 180000, 50, [Third], 0, RunId: 77);
        using var store = new PlaybackStore(s.Audio, s.Repo, s.Routes, api, () => s.Now);
        await store.PlayQueueAsync([First, Next]);
        await store.SelectOutputTargetAsync(SourceSpeaker);
        var receipt = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        var undo = 0;
        s.Http.Intercept = request =>
        {
            if (request.RequestUri!.AbsolutePath.EndsWith("/handoff")) return receipt.Task;
            if (request.RequestUri.AbsolutePath.EndsWith("/commands")) undo++;
            return null;
        };
        if (change is "pause" or "skip-while-pausing") calls.Pause = new(TaskCreationOptions.RunContinuationsAsynchronously);
        var move = store.HandoffCurrentToTargetAsync(TargetTv);
        Assert.False(move.IsCompleted);
        if (change == "confirm") await store.HandleLocalEndAsync();
        if (change == "skip") await store.NextAsync();
        if (change == "replace")
        {
            calls.Snapshot = calls.Snapshot with { RunId = 78 };
            await store.RefreshActiveRemoteSnapshotAsync();
        }
        receipt.SetResult(new HttpResponseMessage(HttpStatusCode.OK) {
            Content = new StringContent("""{"confirmed":true,"command":{"id":"this-load"}}""") });
        if (calls.Pause != null)
        {
            await calls.Pausing.Task.WaitAsync(TimeSpan.FromSeconds(3));
            if (change == "pause") await store.HandleLocalEndAsync();
            else await store.NextAsync();
            calls.Pause.SetResult(new(true, ""));
        }
        var keep = change is "confirm" or "pause";
        Assert.Equal(keep, await move.WaitAsync(TimeSpan.FromSeconds(5)));
        Assert.Equal(keep ? 0 : 1, undo);
        Assert.Equal(keep ? TargetTv : SourceSpeaker, store.ActiveOutputTarget);
        Assert.Equal(keep ? Next.Id : First.Id, store.CaptureSessionSnapshot()!.TrackId);
        Assert.True(s.Audio.Running);
    }

    [Fact]
    public async Task BackgroundEndDoesNotDropSpeakerSkipResult()
    {
        using var s = new Scene();
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStoreTests.PlaybackStub>();
        var calls = (PlaybackStoreTests.PlaybackStub)api;
        using var store = new PlaybackStore(s.Audio, s.Repo, s.Routes, api);
        await store.PlayQueueAsync([First, Next]);
        await store.SelectOutputTargetAsync(SourceSpeaker);
        calls.Skip = new(TaskCreationOptions.RunContinuationsAsynchronously);
        var request = store.NextAsync();
        Assert.False(request.IsCompleted);
        await store.HandleLocalEndAsync();
        calls.Skip.SetResult(new(false, "skip-declined"));
        await request;
        Assert.Contains("skip-declined", store.StatusBanner);
        Assert.False(store.IsSwitchingTrack);
        Assert.Equal(Next.Id, store.CaptureSessionSnapshot()!.TrackId);
    }

    [Fact]
    public async Task BackgroundEndCannotInvalidateSpeakerSongConfirmation()
    {
        using var s = new Scene();
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStoreTests.PlaybackStub>();
        using var store = new PlaybackStore(s.Audio, s.Repo, s.Routes, api);
        await store.PlayQueueAsync([First, Next]);
        await store.SelectOutputTargetAsync(SourceSpeaker);
        var reply = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Http.Intercept = req => req.RequestUri!.AbsolutePath.EndsWith("/handoff") ? reply.Task : null;
        var sent = new List<TrackItem>();
        var request = store.PlayQueueAsync([Third], onConfirmed: sent.Add);
        Assert.False(request.IsCompleted);
        await store.HandleLocalEndAsync();
        reply.SetResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("""{"confirmed":true}""") });
        await request;
        Assert.Equal(Third, Assert.Single(sent));
        Assert.Equal(Next.Id, store.CaptureSessionSnapshot()!.TrackId);
        Assert.Equal(Third.Id, store.CurrentTrack?.Id);
        Assert.False(store.IsBuffering);
    }

    [Fact]
    public async Task BackgroundShuffleStartsANewRoundWithThePreviousTrackFirst()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next, Third], 2, shuffled: true);
        await s.Store.SelectOutputTargetAsync(SourceSpeaker);
        await s.Store.HandleLocalEndAsync();
        var saved = s.Store.CaptureSessionSnapshot()!;
        Assert.Equal(Third, saved.Tracks[0]);
        Assert.Equal(1, saved.Index);
        Assert.Equal(saved.Tracks[1].Id, saved.TrackId);
        Assert.Equal(3, saved.Tracks.Distinct().Count());
    }

    [Theory]
    [InlineData("clock")]
    [InlineData("handover")]
    [InlineData("background")]
    public async Task ShortSongEndsBetweenClockTicksAndEntersHistoryOnce(string path)
    {
        using var s = new Scene(seamless: path == "handover");
        if (path == "handover")
        {
            await s.Ready();
            ((SeamPlayer)s.Audio).Cross();
        }
        else await s.Store.PlayQueueAsync([First, Next]);
        if (path == "background") await s.Store.SelectOutputTargetAsync(SourceSpeaker);
        s.Audio.Running = false;
        s.Audio.At = s.Audio.Length = 0.015;
        if (path != "background")
        {
            s.Store.SyncFromClock();
            s.Store.SyncFromClock();
        }
        await s.Store.HandleLocalEndAsync();
        Assert.Equal(path == "handover" ? [First.Id, Next.Id] : new[] { First.Id }, s.History);
    }
}
