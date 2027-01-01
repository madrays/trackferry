using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    private sealed class SeamPlayer(CoreMusicRepository repo) : Player(repo), IGaplessEngine
    {
        internal sealed class Prepared(string path) : IPreparedNext
        {
            public string Path => path;
            public bool Armed, Playing, Released;
            public bool Arm() => Armed = !Released;
            public bool Started(bool cancel)
            {
                if (cancel) Armed = false;
                return Playing;
            }
            public void Dispose() => Released = true;
        }
        public Prepared? Upcoming;
        public Action? Preparing;
        public bool Reject;
        public IPreparedNext? PrepareNext(string path)
        {
            Assert.True(File.Exists(path));
            Upcoming = new Prepared(path);
            Preparing?.Invoke();
            return Reject ? null : Upcoming;
        }
        public void Cross()
        {
            Assert.True(Upcoming is { Armed: true, Released: false });
            Upcoming!.Playing = true;
            At = 1.25;
        }
    }

    [Fact]
    public async Task SeamPublishesClockHistoryQueueLyricsAndFileOnce()
    {
        using var s = new Scene(seamless: true);
        var player = (SeamPlayer)s.Audio;
        await s.Ready();
        var notifications = new List<string>();
        s.Store.CurrentTrackChanged += (_, song) => notifications.Add(song!.Id);
        var lyrics = s.Http.Lyrics;
        player.Cross();
        s.Store.SyncFromClock();
        player.End(); // 旧歌迟到的结束事件不能再推进一项
        s.Store.SyncFromClock();
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.Equal(1, s.Store.CurrentQueueIndex);
        Assert.Equal(1.25, s.Store.DisplayedPositionSeconds);
        Assert.Equal(Next.Id, s.Store.Mv.Song()!.Track);
        Assert.True(s.Store.IsPlaying);
        Assert.False(s.Store.IsSwitchingTrack);
        Assert.Equal([First.Id, Next.Id], s.History);
        Assert.Equal([Next.Id], notifications);
        Assert.Equal(1, player.Starts);
        Assert.Single(player.Opened);
        var snapshot = s.Store.CaptureSessionSnapshot()!;
        Assert.Equal((Next.Id, 1, 1.25), (snapshot.TrackId, snapshot.Index, snapshot.Position));
        Assert.True(SpinWait.SpinUntil(() => s.Http.Lyrics > lyrics, 2000));
        var path = player.Upcoming!.Path;
        Assert.Equal((0L, 4096L), s.Cache.Usage);
        s.Cache.Clear();
        Assert.True(File.Exists(path));
        await s.Store.NextAsync();
        Assert.Equal(Third, s.Store.CurrentTrack);
        Assert.False(File.Exists(path));
    }

    [Theory]
    [InlineData(OutputTargetKind.AndroidTv)]
    [InlineData(OutputTargetKind.XiaoAiSpeaker)]
    public async Task HandoffBetweenSeamAndNextUiTickTakesNewOccurrence(OutputTargetKind kind)
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        ((SeamPlayer)s.Audio).Cross();
        s.Http.JsonReplies["/api/client/v1/handoff"] = """{"confirmed":true}""";
        Assert.True(await s.Store.HandoffCurrentToTargetAsync(new("fiction", "设备", kind, "", true, false)));
        using var body = JsonDocument.Parse(s.Http.Handoff!);
        Assert.Equal(1, body.RootElement.GetProperty("index").GetInt32());
        Assert.Equal(1250, body.RootElement.GetProperty("position_ms").GetInt32());
        Assert.False(s.Audio.Running);
    }

    [Theory]
    [InlineData("insert")]
    [InlineData("remove")]
    [InlineData("move")]
    [InlineData("shuffle")]
    [InlineData("quality")]
    [InlineData("account")]
    [InlineData("clear")]
    [InlineData("end")]
    [InlineData("deadline")]
    [InlineData("mv")]
    [InlineData("seek")]
    [InlineData("soundcard")]
    [InlineData("remote")]
    [InlineData("manual")]
    [InlineData("off")]
    public async Task PendingDecoderCannotCrossAfterInvalidation(string operation)
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        var prepared = ((SeamPlayer)s.Audio).Upcoming!;
        Assert.True(prepared.Armed);
        switch (operation)
        {
            case "insert": s.Store.EnqueueNext(Third); break;
            case "remove": s.Store.RemoveQueueItem(1); break;
            case "move": s.Store.MoveUpcoming(1, 2); break;
            case "shuffle": s.Store.PlaybackMode = PlaybackMode.Shuffle; break;
            case "quality": s.Repo.ConfigureServer(s.Config with { LanQuality = AudioQuality.Low128 }); break;
            case "account": await s.Store.ResetAccountAsync(); break;
            case "clear": s.Cache.Clear(); break;
            case "end": Assert.True(s.Store.PauseAfterCurrent()); s.Audio.End(); Assert.False(s.Audio.Running); break;
            case "deadline":
                s.Store.SleepUntil = s.Now.AddSeconds(2);
                s.Now = s.Now.AddSeconds(2);
                await s.Store.CheckSleepAsync();
                Assert.False(s.Audio.Running);
                break;
            case "mv": s.Store.Mv.Pause(); break;
            case "seek": await s.Store.CommitSeekAsync(TimeSpan.FromSeconds(50)); break;
            case "soundcard": s.Store.OutputChanging(); break;
            case "remote": await s.Store.SelectOutputTargetAsync(new("mock", "电视", OutputTargetKind.AndroidTv, "", true, false)); break;
            case "manual": await s.Store.PlayQueueIndexAsync(2); break;
            case "off": s.Configure(new(PreloadNetwork.Off)); break;
        }
        Assert.True(prepared.Released && !prepared.Armed);
        s.Store.SyncFromClock();
        Assert.DoesNotContain(Next.Id, s.History);
    }

    [Fact]
    public async Task FailedProbeKeepsTheNormalEndPathAndLateProbeHasNoAuthority()
    {
        using var s = new Scene(seamless: true);
        var player = (SeamPlayer)s.Audio;
        player.Reject = true;
        await s.Ready();
        player.End();
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.Equal(2, player.Starts);
        player.Reject = false;
        using var release = new ManualResetEventSlim(false);
        var preparing = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        player.Preparing = () => { preparing.SetResult(); release.Wait(TimeSpan.FromSeconds(5)); };
        s.Stable();
        await preparing.Task.WaitAsync(TimeSpan.FromSeconds(5));
        s.Store.EnqueueNext(First);
        release.Set();
        await s.Cache.Pending;
        Assert.True(player.Upcoming is { Released: true, Armed: false });
        Assert.Equal(Next, s.Store.CurrentTrack);
    }

    [Theory]
    [InlineData(PlaybackMode.RepeatOne, 0)]
    [InlineData(PlaybackMode.RepeatAll, 1)]
    [InlineData(PlaybackMode.Shuffle, 1)]
    public async Task ReusedSourcePreservesRepeatedPositionsAndCountsEveryOccurrence(PlaybackMode mode, int index)
    {
        using var s = new Scene(seamless: true);
        await s.Store.PlayQueueAsync([First, First, Third]);
        s.Store.PlaybackMode = mode;
        s.Stable();
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        ((SeamPlayer)s.Audio).Cross();
        s.Store.SyncFromClock();
        Assert.Equal(index, s.Store.CurrentQueueIndex);
        Assert.Equal([First.Id,First.Id], s.History);
        Assert.Single(s.Audio.Opened);
    }
}
