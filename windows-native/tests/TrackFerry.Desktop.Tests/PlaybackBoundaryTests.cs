using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData(OutputTargetKind.XiaoAiSpeaker)]
    [InlineData(OutputTargetKind.DlnaRenderer)]
    public async Task LegacyQueueStartRetriesItemsOnceAndKeepsTheOriginalSession(OutputTargetKind kind)
    {
        using var s = new Scene();
        const string bad = """{"error":"bad_queue","message":"接力队列或进度无效"}""";
        var loads = new List<JsonElement>();
        int sessions = 0;
        var fail = (Status: HttpStatusCode.BadRequest, Error: bad);
        var rejectAll = false;
        s.Http.Intercept = request =>
        {
            var path = request.RequestUri!.AbsolutePath;
            static Task<HttpResponseMessage> Reply(HttpStatusCode status, string text) =>
                Task.FromResult(new HttpResponseMessage(status) { Content = new StringContent(text) });
            if (path.EndsWith("/ping")) return Reply(HttpStatusCode.OK, """{"capabilities":{"play_sessions":true}}""");
            if (path.EndsWith("/play-sessions"))
            {
                sessions++;
                return Reply(HttpStatusCode.Created, """{"id":"q","index":0,"total":20001}""");
            }
            if (!path.EndsWith("/handoff") && !path.EndsWith("/commands")) return null;
            var msg = JsonSerializer.Deserialize<JsonElement>(request.Content!.ReadAsStringAsync().GetAwaiter().GetResult());
            loads.Add(msg);
            if (rejectAll || !msg.TryGetProperty("from", out _) && msg.GetProperty("index").GetInt32() == -1)
                return Reply(fail.Status, fail.Error);
            return Reply(HttpStatusCode.OK, """{"confirmed":true,"run_id":7,"command":{"id":"sent"}}""");
        };
        Assert.True(await s.Repo.HandoffToRemoteAsync(kind, "desk", [First, Next], -1, TimeSpan.Zero));
        Assert.Equal(new[] { -1, 0 }, loads.Select(x => x.GetProperty("index").GetInt32()));
        Assert.Equal(loads[0].GetProperty("items").GetRawText(), loads[1].GetProperty("items").GetRawText());
        loads.Clear();
        var rows = Enumerable.Range(1, 20001).Select(i => First with { Id = i.ToString() }).ToArray();
        Assert.True(await s.Repo.HandoffToRemoteAsync(kind, "desk", rows, -1, TimeSpan.Zero));
        Assert.Equal(1, sessions);
        Assert.Equal("q", Assert.Single(loads).GetProperty("from").GetProperty("session").GetString());
        Assert.Equal(-1, loads[0].GetProperty("index").GetInt32());
        rejectAll = true;
        foreach (var (start, status, error, count) in new[] {
            (-1, HttpStatusCode.BadRequest, bad, 2), (0, HttpStatusCode.BadRequest, bad, 1),
            (-1, HttpStatusCode.BadRequest, """{"error":"other"}""", 1),
            (-1, HttpStatusCode.Conflict, """{"error":"cannot_push","message":"不能转码"}""", 1) })
        {
            string? note = null;
            loads.Clear();
            fail = (status, error);
            Assert.False(await s.Repo.HandoffToRemoteAsync(kind, "desk", [First, Next], start, TimeSpan.Zero, notice: text => note = text));
            Assert.Equal(count, loads.Count);
            if (status == HttpStatusCode.Conflict) Assert.Equal("不能转码", note);
        }
    }

    [Theory]
    [InlineData(OutputTargetKind.AndroidTv, "end")]
    [InlineData(OutputTargetKind.DlnaRenderer, "end")]
    [InlineData(OutputTargetKind.XiaoAiSpeaker, "end")]
    [InlineData(OutputTargetKind.DlnaRenderer, "pause")]
    [InlineData(OutputTargetKind.XiaoAiSpeaker, "pause")]
    [InlineData(OutputTargetKind.DlnaRenderer, "relay")]
    [InlineData(OutputTargetKind.XiaoAiSpeaker, "relay")]
    public async Task LocalChangeDuringConfirmationWithdrawsOnlyTheConfirmedPlayback(OutputTargetKind kind, string action)
    {
        using var s = new Scene();
        var relay = action == "relay";
        var rows = relay ? Enumerable.Repeat(First, ListRules.MaxQueue + 1).ToArray() : [First, Next];
        rows[1] = Next;
        await s.Store.PlayQueueAsync(rows);
        var confirmation = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sent = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var pauses = new List<(string Path, JsonElement Body)>();
        s.Http.Intercept = request =>
        {
            var path = request.RequestUri!.AbsolutePath;
            if (path.EndsWith("/ping")) return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
                { Content = new StringContent("""{"capabilities":{"play_sessions":true}}""") });
            if (path.EndsWith("/play-sessions")) return Task.FromResult(new HttpResponseMessage(HttpStatusCode.Created)
                { Content = new StringContent(JsonSerializer.Serialize(new { id = "q", total = rows.Length, index = 0 })) });
            if (path.EndsWith("/handoff") || path.EndsWith("/commands") && !sent.Task.IsCompleted)
            {
                sent.TrySetResult();
                return confirmation.Task;
            }
            if (!path.EndsWith("/pause") && !path.EndsWith("/commands")) return null;
            pauses.Add((path, JsonSerializer.Deserialize<JsonElement>(request.Content!.ReadAsStringAsync().GetAwaiter().GetResult())));
            return Task.FromResult(path.EndsWith("/pause") ? new HttpResponseMessage(HttpStatusCode.NoContent) :
                new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("""{"confirmed":true}""") });
        };
        var handoff = s.Store.HandoffCurrentToTargetAsync(new("fixture", "设备", kind, "", true, false));
        await sent.Task.WaitAsync(TimeSpan.FromSeconds(5));
        if (action == "pause") await s.Store.TogglePlayPauseAsync();
        else
        {
            s.Audio.Resumed = new(TaskCreationOptions.RunContinuationsAsynchronously);
            s.Audio.Running = false;
            s.Audio.End();
            await s.Audio.Resumed.Task.WaitAsync(TimeSpan.FromSeconds(5));
        }
        confirmation.SetResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(
            kind == OutputTargetKind.XiaoAiSpeaker ? """{"confirmed":true,"run_id":77}""" :
            """{"confirmed":true,"command":{"id":"old-load"}}""") });
        Assert.False(await handoff);
        Assert.Equal(action != "pause", s.Audio.Running);
        Assert.Equal(action == "pause" ? First.Id : Next.Id, s.Store.CurrentTrack!.Id);
        var pause = Assert.Single(pauses);
        if (kind == OutputTargetKind.XiaoAiSpeaker)
        {
            Assert.Equal("/api/devices/fixture/handoff/pause", pause.Path);
            Assert.Equal(77, pause.Body.GetProperty("run_id").GetInt64());
        }
        else
        {
            Assert.Equal("/api/client/v1/outputs/fixture/commands", pause.Path);
            Assert.Equal("old-load", pause.Body.GetProperty("load_id").GetString());
            Assert.Equal("pause", pause.Body.GetProperty("action").GetString());
        }
    }

    private sealed class EndCompletion : SynchronizationContext
    {
        public TaskCompletionSource Done { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public override void OperationCompleted() => Done.TrySetResult();
    }

    private static async Task StartPair(Scene s, bool library)
    {
        if (library)
        {
            var tracks = Enumerable.Range(0, ListRules.Page + 1).Select(i => First with { Id = $"{101+i}" }).ToArray();
            await s.Store.RestoreAfterUpdateAsync(new PlaybackUpdateState(tracks, 0, "album", false, First.Id, true, 0,
                PlaybackMode.Sequential, 0));
        }
        else await s.Store.PlayQueueAsync([First, Next]);
    }

    // 等待异步事件处理真正结束，避免依靠延时断言“没有重播”。
    private static Task RaiseEnd(Scene s)
    {
        var completion = new EndCompletion();
        var before = SynchronizationContext.Current;
        try
        {
            SynchronizationContext.SetSynchronizationContext(completion);
            s.Audio.Running = false;
            s.Audio.End();
        }
        finally { SynchronizationContext.SetSynchronizationContext(before); }
        return completion.Done.Task;
    }

    [Theory]
    [InlineData("sleep")]
    [InlineData("mv")]
    [InlineData("manual")]
    [InlineData("background")]
    public async Task EndAlreadyQueuedBeforePauseCannotStartAnotherSong(string pause)
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        var local = s.Store.ActiveOutputTarget;
        if (pause == "background")
            await s.Store.SelectOutputTargetAsync(new("fixture", "电视", OutputTargetKind.AndroidTv, "", true, false));
        Action? delayed = null;
        s.Store.SetUiDispatcher(action => delayed = action);
        var completed = RaiseEnd(s);
        s.Store.SetUiDispatcher(null);
        Assert.NotNull(delayed);
        if (pause == "mv") s.Store.Mv.Pause();
        else if (pause == "manual") await s.Store.TogglePlayPauseAsync();
        else
        {
            s.Store.ScheduleSleep(local, s.Now.AddSeconds(1));
            s.Now = s.Now.AddSeconds(1);
            await s.Store.CheckSleepAsync();
        }
        Assert.False(s.Audio.Running);
        delayed();
        await completed.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.False(s.Audio.Running);
        Assert.Single(s.Audio.Opened);
        Assert.Equal(First.Id, s.Store.CaptureSessionSnapshot()!.TrackId);
    }

    [Theory]
    [InlineData(false, "sleep")]
    [InlineData(false, "mv")]
    [InlineData(false, "replace")]
    [InlineData(true, "sleep")]
    [InlineData(true, "mv")]
    public async Task PausingWhileTheEndedSongSelectsItsSuccessorWins(bool library, string pause)
    {
        using var s = new Scene();
        await StartPair(s, library);
        var posted = new TaskCompletionSource<Action>(TaskCreationOptions.RunContinuationsAsynchronously);
        var dispatches = 0;
        s.Store.SetUiDispatcher(action =>
        {
            if (Interlocked.Increment(ref dispatches) == 2) posted.TrySetResult(action);
            else action();
        });
        var completed = RaiseEnd(s);
        var install = await posted.Task.WaitAsync(TimeSpan.FromSeconds(5));
        s.Store.SetUiDispatcher(null);
        if (pause == "replace") await s.Store.PlayQueueIndexAsync(0);
        else if (pause == "mv") s.Store.Mv.Pause();
        else
        {
            s.Store.ScheduleSleep(s.Store.ActiveOutputTarget, s.Now);
            await s.Store.CheckSleepAsync();
        }
        install();
        await completed.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(pause == "replace", s.Audio.Running);
        Assert.Equal(pause == "replace" ? 2 : 1, s.Audio.Opened.Count);
        Assert.Equal(First.Id, s.Store.CaptureSessionSnapshot()!.TrackId);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task EndPublishesTheNewPositionAndSongInOneUiTurn(bool library)
    {
        using var s = new Scene();
        await StartPair(s, library);
        var split = false;
        s.Store.SetUiDispatcher(action =>
        {
            action();
            if (s.Store.Queue[s.Store.CurrentQueueIndex].Id != s.Store.CurrentTrack?.Id) split = true;
        });
        var completed = RaiseEnd(s);
        await completed.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(1, s.Store.CurrentQueueIndex);
        Assert.False(split);
    }

    [Fact]
    public async Task SnapshotBeforeFirstUiTickContainsTheNewSongAndItsClock()
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        ((SeamPlayer)s.Audio).Cross();
        var saved = s.Store.CaptureSessionSnapshot()!;
        Assert.Equal(Next.Id, saved.TrackId);
        Assert.Equal(1, saved.Index);
        Assert.Equal(1.25, saved.Position);
        s.Store.SyncFromClock();
        Assert.Equal([First.Id, Next.Id], s.History);
    }

    [Fact]
    public async Task ClosingBetweenWriteAndUiTickReportsTheHeardSongOnce()
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        ((SeamPlayer)s.Audio).Cross();
        s.Store.Dispose();
        Assert.Equal([First.Id, Next.Id], s.History);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task SwitchOwnsQueueImmediatelyButHistoryWaitsForProgress(bool writeFailed)
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        var player = (SeamPlayer)s.Audio;
        player.Cross();
        player.At = 0;
        player.Running = !writeFailed;
        s.Store.SyncFromClock();
        Assert.Equal(Next.Id, s.Store.CurrentTrack!.Id);
        Assert.Equal(1, s.Store.CaptureSessionSnapshot()!.Index);
        Assert.Equal(0, s.Store.PositionSeconds);
        Assert.Equal(!writeFailed, s.Store.IsPlaying);
        Assert.Equal([First.Id], s.History);
        if (writeFailed) await s.Store.TogglePlayPauseAsync();
        s.Store.SyncFromClock();
        Assert.Equal([First.Id], s.History);
        s.Tick(0.05);
        s.Tick(1);
        Assert.Equal([First.Id, Next.Id], s.History);
        Assert.Single(player.Opened);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task OutputFailureBeforeProgressAlsoPausesSystemControls(bool beforeFirstTick)
    {
        using var s = new Scene(seamless: true);
        await s.Ready();
        var player = (SeamPlayer)s.Audio;
        var controlsPlaying = true;
        s.Store.PlaybackStateChanged += (_, playing) => controlsPlaying = playing;
        player.Cross();
        player.At = 0;
        if (!beforeFirstTick) s.Store.SyncFromClock();
        player.Running = false;
        s.Store.SyncFromClock();
        Assert.False(controlsPlaying);
        Assert.False(s.Store.IsPlaying);
        Assert.Equal([First.Id], s.History);
    }

    [Theory]
    [InlineData("sleep")]
    [InlineData("return")]
    [InlineData("return-sleep")]
    [InlineData("hide")]
    [InlineData("speaker-song")]
    public async Task RemoteViewAtEndUsesLocalIntentAfterPageRead(string action)
    {
        using var s = new Scene();
        const int last = ListRules.Page - 1;
        var tracks = Enumerable.Range(0, ListRules.Page + 1).Select(i => First with { Id = $"{101+i}" }).ToArray();
        await s.Store.RestoreAfterUpdateAsync(new PlaybackUpdateState(tracks, last, "album", false, tracks[last].Id, true, 0,
            PlaybackMode.Sequential, 0));
        var local = s.Store.ActiveOutputTarget;
        var remote = new OutputTarget("speaker", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false);
        if (action != "hide") await s.Store.SelectOutputTargetAsync(remote);
        // 用带读屏障的同内容队列，精确停在曲终选择下一页期间。
        var field = typeof(PlaybackStore).GetField(action == "hide" ? "_libraryQueue" : "_savedLibraryQueue",
            System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance)!;
        var library = (LibraryPlaybackQueue)field.GetValue(s.Store)!;
        var rows = library.Complete(default);
        var reading = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var release = new ManualResetEventSlim();
        field.SetValue(s.Store, new SelectionPlaybackQueue(rows, () =>
        {
            if (reading.TrySetResult()) return release.Wait(TimeSpan.FromSeconds(10));
            return true;
        }));
        library.Dispose();
        var done = RaiseEnd(s);
        try
        {
            await reading.Task.WaitAsync(TimeSpan.FromSeconds(5));
            if (action.StartsWith("return")) await s.Store.SelectOutputTargetAsync(local);
            if (action == "hide") await s.Store.SelectOutputTargetAsync(remote);
            if (action == "speaker-song") await s.Store.PlayQueueAsync([Third]);
            if (action.EndsWith("sleep"))
            {
                s.Store.ScheduleSleep(local, s.Now);
                await s.Store.CheckSleepAsync();
            }
        }
        finally { release.Set(); }
        await done.WaitAsync(TimeSpan.FromSeconds(5));
        var advance = action is "return" or "hide" or "speaker-song";
        Assert.Equal(advance, s.Audio.Running);
        Assert.Equal(advance ? 2 : 1, s.Audio.Opened.Count);
        var saved = s.Store.CaptureSessionSnapshot()!;
        Assert.Equal(advance ? last + 1 : last, saved.Index);
        Assert.Equal(tracks[saved.Index].Id, saved.TrackId);
        Assert.Equal(action.StartsWith("return") ? local : remote, s.Store.ActiveOutputTarget);
    }
}
