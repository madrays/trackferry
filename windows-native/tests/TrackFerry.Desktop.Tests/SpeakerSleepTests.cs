using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class SpeakerSleepTests
{
    private static readonly OutputTarget A = new("speaker-a", "音箱甲", OutputTargetKind.XiaoAiSpeaker, "", true, false)
    { CanTakeOverSpeaker = true };
    private static readonly OutputTarget B = A with { Id = "speaker-b", Name = "音箱乙" };
    private static readonly SpeakerSleepReply Idle = new(SpeakerSleepResult.Ok, new(SpeakerSleepPhase.Idle, 500_000, 0, "0"));
    private static readonly SpeakerSleepReply Active = new(SpeakerSleepResult.Ok, new(SpeakerSleepPhase.Active, 500_000, 509_000, "rev-a"));
    private static readonly SpeakerSleepReply Old = new(SpeakerSleepResult.Unsupported);

    [Theory]
    [InlineData("play")]
    [InlineData("next")]
    public async Task MvReturnUsesPausedRun(string action)
    {
        using var server = new FakeServer();
        using var api = new HttpTrackFerryApiClient(server.Url);
        var send = api.PressMvFarAsync(A, action, new(true, false, "7", "42"));
        var post = await server.NextAsync();
        using var body = await JsonDocument.ParseAsync(post.Request.InputStream);
        FakeServer.Answer(post, 200, "{}");
        await send;
        Assert.EndsWith("/control", post.Request.RawUrl);
        Assert.Equal(action, body.RootElement.GetProperty("action").GetString());
        Assert.Equal(42, body.RootElement.GetProperty("run_id").GetInt64());
    }

    [Fact]
    public async Task HttpUsesMemberControlPathAndOpaqueRevisionForSetAndCancel()
    {
        using var server = new FakeServer();
        using var api = new HttpTrackFerryApiClient(server.Url);
        const string device = "speaker:toy/甲";
        var read = api.GetSpeakerSleepAsync(device);
        var get = await server.NextAsync();
        Assert.Equal("GET", get.Request.HttpMethod);
        Assert.Equal($"/api/devices/{Uri.EscapeDataString(device)}/sleep-timer", get.Request.RawUrl);
        FakeServer.Answer(get, 200, """{"state":"idle","server_now_ms":500000,"deadline_ms":0,"revision":"0"}""");
        Assert.Equal(Idle, await read);
        var save = api.SetSpeakerSleepAsync(device, 15, "0");
        await AssertWriteAsync(server, 15, "0", """{"state":"active","server_now_ms":500000,"deadline_ms":509000,"revision":"rev-a"}""");
        Assert.Equal(Active, await save);
        var cancel = api.SetSpeakerSleepAsync(device, 0, "rev-a");
        await AssertWriteAsync(server, 0, "rev-a", """{"state":"idle","server_now_ms":500000,"deadline_ms":0,"revision":"0"}""");
        Assert.Equal(Idle, await cancel);
    }

    private static async Task AssertWriteAsync(FakeServer server, int minutes, string revision, string reply)
    {
        var post = await server.NextAsync();
        Assert.Equal("POST", post.Request.HttpMethod);
        Assert.EndsWith("/sleep-timer", post.Request.RawUrl);
        Assert.Equal("trackferry", post.Request.Headers["X-Requested-With"]);
        using var body = await JsonDocument.ParseAsync(post.Request.InputStream);
        Assert.Equal(minutes, body.RootElement.GetProperty("minutes").GetInt32());
        Assert.Equal(revision, body.RootElement.GetProperty("expected_revision").GetString());
        FakeServer.Answer(post, 200, reply);
    }

    [Theory]
    [InlineData(404, "{\"error\":\"not_found\"}", SpeakerSleepResult.Unsupported)]
    [InlineData(405, "Method Not Allowed", SpeakerSleepResult.Unconfirmed)]
    [InlineData(405, "", SpeakerSleepResult.Unconfirmed)]
    [InlineData(405, "{\"error\":\"method_not_allowed\"}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(404, "404 page not found", SpeakerSleepResult.Unconfirmed)]
    [InlineData(404, "{}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(404, "{\"error\":\"proxy_error\"}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(404, "<html>not_found</html>", SpeakerSleepResult.Unconfirmed)]
    [InlineData(502, "{\"error\":\"not_found\"}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(404, "{\"error\":\"no_device\"}", SpeakerSleepResult.NoDevice)]
    [InlineData(409, "{\"error\":\"device_off\"}", SpeakerSleepResult.DeviceOff)]
    [InlineData(409, "{\"error\":\"revision_conflict\"}", SpeakerSleepResult.Conflict)]
    [InlineData(403, "{\"error\":\"local_only\"}", SpeakerSleepResult.Forbidden)]
    [InlineData(401, "{}", SpeakerSleepResult.Forbidden)]
    [InlineData(405, "<!doctype html><title>代理错误</title>", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, "<!doctype html><title>登录</title>", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, "{\"state\":\"idle\",\"deadline_ms\":0}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, "{\"state\":\"idle\",\"server_now_ms\":500000,\"deadline_ms\":0,\"revision\":\"\"}", SpeakerSleepResult.Unconfirmed)]
    [InlineData(201, """{"state":"idle","server_now_ms":1,"deadline_ms":0,"revision":"0"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"idle","server_now_ms":1,"deadline_ms":0,"revision":"rev"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"idle","server_now_ms":1,"deadline_ms":1,"revision":"0"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"idle","server_now_ms":1,"deadline_ms":0,"revision":"0","message":null}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"other","server_now_ms":1,"deadline_ms":2,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":"1","deadline_ms":2,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":-1,"deadline_ms":2,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":1,"deadline_ms":2.5,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":1,"deadline_ms":9223372036854775807,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":1,"deadline_ms":2,"revision":1}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"active","server_now_ms":1,"deadline_ms":2,"revision":" "}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"stopping","server_now_ms":2,"deadline_ms":1,"revision":"0"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"stopping","server_now_ms":2,"deadline_ms":1,"revision":"r"}""", SpeakerSleepResult.Ok)]
    [InlineData(200, """{"state":"failed","server_now_ms":2,"deadline_ms":0,"revision":"r"}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"failed","server_now_ms":2,"deadline_ms":1,"revision":"r","message":false}""", SpeakerSleepResult.Unconfirmed)]
    [InlineData(200, """{"state":"failed","server_now_ms":2,"deadline_ms":1,"revision":"r","message":"未暂停"}""", SpeakerSleepResult.Ok)]
    [InlineData(503, "{}", SpeakerSleepResult.Unconfirmed)]
    public async Task HttpDistinguishesUnsupportedFromDeniedAndUnknown(int status, string body, SpeakerSleepResult expected)
    {
        using var server = new FakeServer();
        using var api = new HttpTrackFerryApiClient(server.Url);
        var modeChanged = false;
        api.ExperienceChanged += (_, _) => modeChanged = true;
        var read = api.GetSpeakerSleepAsync(A.Id);
        FakeServer.Answer(await server.NextAsync(), status, body);
        Assert.Equal(expected, (await read).Result);
        Assert.Equal(status == 403, modeChanged);
    }

    [Theory]
    [InlineData(15, 404, """{"error":"not_found"}""")]
    [InlineData(15, 200, """{"state":"idle","server_now_ms":1,"deadline_ms":0,"revision":"0"}""")]
    [InlineData(15, 200, """{"state":"active","server_now_ms":1,"deadline_ms":2,"revision":"old"}""")]
    [InlineData(15, 200, """{"state":"failed","server_now_ms":2,"deadline_ms":1,"revision":"new"}""")]
    [InlineData(0, 200, """{"state":"stopping","server_now_ms":2,"deadline_ms":1,"revision":"old"}""")]
    [InlineData(0, 200, """{"state":"active","server_now_ms":1,"deadline_ms":2,"revision":"new"}""")]
    public async Task HttpWriteMustConfirmTheRequestedTransition(int minutes, int status, string body)
    {
        using var server = new FakeServer();
        using var api = new HttpTrackFerryApiClient(server.Url);
        var save = api.SetSpeakerSleepAsync(A.Id, minutes, "old");
        FakeServer.Answer(await server.NextAsync(), status, body);
        Assert.Equal(SpeakerSleepResult.Unconfirmed, (await save).Result);
    }

    [Fact]
    public async Task InterruptedReadCannotEnableLegacySleep()
    {
        using var server = new FakeServer();
        using var api = new HttpTrackFerryApiClient(server.Url);
        using var stop = new CancellationTokenSource();
        var pending = api.GetSpeakerSleepAsync(A.Id, stop.Token);
        await server.NextAsync();
        stop.Cancel();
        Assert.Equal(SpeakerSleepResult.Unconfirmed, (await pending).Result);
    }

    [Fact]
    public async Task HttpPureListeningMakesNoRequest()
    {
        using var api = new HttpTrackFerryApiClient("http://127.0.0.1:1") { HomeControlAllowed = false };
        using var stop = new CancellationTokenSource();
        stop.Cancel();
        Assert.Equal(SpeakerSleepResult.Forbidden, (await api.GetSpeakerSleepAsync(A.Id, stop.Token)).Result);
        Assert.Equal(SpeakerSleepResult.Forbidden, (await api.SetSpeakerSleepAsync(A.Id, 15, "0", stop.Token)).Result);
    }

    [Fact]
    public async Task DeadlineReadsOnlyAndExplicitCancelUsesTheLastReadRevision()
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Idle);
        s.Results.Write = (_, minutes, _) => Task.FromResult(minutes == 0 ? Idle : Active);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.False(s.Store.ScheduleSleep(A, s.Now));
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!));
        Assert.Equal<TimeSpan?>(TimeSpan.FromSeconds(9), s.Store.SpeakerSleepRemaining);
        s.Now = s.Now.AddHours(4); // 本机墙钟跳变不改变服务端剩余时间
        s.Clock.Advance(TimeSpan.FromSeconds(8));
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal<TimeSpan?>(TimeSpan.FromSeconds(1), s.Store.SpeakerSleepRemaining);
        Assert.Single(s.Results.Reads);
        s.Clock.Advance(TimeSpan.FromSeconds(1));
        s.Results.Read = _ => Task.FromResult(Active with { Timer = Active.Timer! with { Phase = SpeakerSleepPhase.Stopping } });
        await s.Store.CheckSleepAsync();
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(SpeakerSleepPhase.Stopping, s.Store.SpeakerSleep!.Timer!.Phase);
        Assert.Equal(2, s.Results.Reads.Count);
        Assert.Single(s.Results.Writes);
        Assert.Empty(s.Results.Pauses);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(2, s.Results.Reads.Count);

        s.Results.Read = _ => Task.FromResult(Active);
        await s.Store.RefreshSpeakerSleepAsync(force: true);
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 0, s.Store.SpeakerSleep!));
        Assert.Equal(new[] { (A.Id, 15, "0"), (A.Id, 0, "rev-a") }, s.Results.Writes);
        Assert.Equal(Idle, s.Store.SpeakerSleep);
    }

    [Theory]
    [InlineData(0)]
    [InlineData(30)]
    public async Task PollKeepsTheVisiblePlanUsableButCannotRetargetAClick(int minutes)
    {
        using var s = new Scene();
        var plan = Active with { Timer = Active.Timer! with { DeadlineMs = 560_000 } };
        s.Results.Read = _ => Task.FromResult(plan);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        var shown = s.Store.SpeakerSleep!;
        s.Clock.Advance(TimeSpan.FromSeconds(12));
        plan = plan with { Timer = plan.Timer! with { ServerNowMs = 513_000 } };
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal<TimeSpan?>(TimeSpan.FromSeconds(47), s.Store.SpeakerSleepRemaining);
        Assert.True(s.Store.CanChangeSpeakerSleep(A, minutes, shown));

        s.Clock.Advance(TimeSpan.FromSeconds(12));
        var poll = new TaskCompletionSource<SpeakerSleepReply>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Results.Read = _ => poll.Task;
        var pending = s.Store.RefreshSpeakerSleepAsync();
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, minutes, shown));
        poll.SetResult(plan with { Timer = plan.Timer! with { Revision = "rev-b", ServerNowMs = 525_000 } });
        await pending;
        Assert.False(s.Store.CanChangeSpeakerSleep(A, minutes, shown));
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, minutes, shown));
        Assert.Empty(s.Results.Writes);

        s.Results.Write = (_, _, _) => Task.FromResult(minutes == 0 ? Idle : Active);
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok,
            await s.Store.ChangeSpeakerSleepAsync(A, minutes, s.Store.SpeakerSleep!));
        Assert.Equal((A.Id, minutes, "rev-b"), Assert.Single(s.Results.Writes));
    }

    [Fact]
    public async Task IdenticalRevisionsCannotCrossOutputsOrReturnToAnOldMenu()
    {
        using var s = new Scene();
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        var shown = s.Store.SpeakerSleep!;
        foreach (var target in new[] { B, A })
        {
            await s.Store.SelectOutputTargetAsync(target);
            await s.Store.RefreshSpeakerSleepAsync();
            Assert.Null(await s.Store.ChangeSpeakerSleepAsync(target, 15, shown));
        }
        Assert.Empty(s.Results.Writes);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ReadAndWriteUseRequestMidpointAndLockAtDeadline(bool write)
    {
        using var s = new Scene();
        var slow = new TaskCompletionSource<SpeakerSleepReply>(TaskCreationOptions.RunContinuationsAsynchronously);
        await s.Store.SelectOutputTargetAsync(A);
        if (write) await s.Store.RefreshSpeakerSleepAsync();
        s.Results.Read = _ => slow.Task;
        s.Results.Write = (_, _, _) => slow.Task;
        Task pending = write ? s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!) : s.Store.RefreshSpeakerSleepAsync();
        s.Clock.Advance(TimeSpan.FromSeconds(4));
        slow.SetResult(Active);
        await pending;
        Assert.Equal<TimeSpan?>(TimeSpan.FromSeconds(7), s.Store.SpeakerSleepRemaining);
        s.Clock.Advance(TimeSpan.FromSeconds(7));
        Assert.Equal<TimeSpan?>(TimeSpan.Zero, s.Store.SpeakerSleepRemaining);
        await AssertReadOnly();
        s.Results.Read = _ => Task.FromResult(Active with { Timer = Active.Timer! with { ServerNowMs = 509_001 } });
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(2, s.Results.Reads.Count);
        await AssertReadOnly();
        s.Results.Read = _ => Task.FromResult(Active with { Timer = Active.Timer! with { Phase = SpeakerSleepPhase.Stopping } });
        await s.Store.RefreshSpeakerSleepAsync(force: true);
        await AssertReadOnly();
        Assert.Equal(write ? 1 : 0, s.Results.Writes.Count);
        Assert.Empty(s.Results.Pauses);

        async Task AssertReadOnly()
        {
            var shown = s.Store.SpeakerSleep!;
            foreach (var minutes in new[] { 0, 30 })
            {
                Assert.False(s.Store.CanChangeSpeakerSleep(A, minutes, shown));
                Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, minutes, shown));
            }
        }
    }

    [Fact]
    public async Task FirstReadAlreadyPastDeadlineIsReadOnlyEvenBeforeTheNextTick()
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Active with { Timer = Active.Timer! with { ServerNowMs = 509_001 } });
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        var shown = s.Store.SpeakerSleep!;
        Assert.Equal<TimeSpan?>(TimeSpan.Zero, s.Store.SpeakerSleepRemaining);
        Assert.False(s.Store.CanChangeSpeakerSleep(A, 0, shown));
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, 15, shown));
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task FailedWriteIsNotSuccessAndOnlySchedulesARead()
    {
        using var s = new Scene();
        var failed = Active with { Timer = Active.Timer! with { Phase = SpeakerSleepPhase.Failed, Message = "未暂停" } };
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        s.Results.Write = (_, _, _) => Task.FromResult(failed);
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Unconfirmed,
            await s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!));
        s.Results.Read = _ => Task.FromResult(failed);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(failed, s.Store.SpeakerSleep);
        Assert.True(s.Store.CanChangeSpeakerSleep(A, 15, s.Store.SpeakerSleep!));
        Assert.Single(s.Results.Writes);
        Assert.Empty(s.Results.Pauses);
    }

    [Theory]
    [InlineData(SpeakerSleepResult.Conflict)]
    [InlineData(SpeakerSleepResult.Unconfirmed)]
    [InlineData(SpeakerSleepResult.Unsupported)]
    public async Task UnconfirmedWriteOnlyRereadsAndCannotEnableLegacyFallback(SpeakerSleepResult result)
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Active);
        s.Results.Write = (_, _, _) => Task.FromResult(new SpeakerSleepReply(result));
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        var shown = s.Store.SpeakerSleep!;
        Assert.Equal<SpeakerSleepResult?>(result == SpeakerSleepResult.Conflict ? result : SpeakerSleepResult.Unconfirmed,
            await s.Store.ChangeSpeakerSleepAsync(A, 0, shown));
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, 0, shown));
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(SpeakerSleepResult.Unconfirmed, s.Store.SpeakerSleep!.Result);
        Assert.False(s.Store.ScheduleSleep(A, s.Now));
        s.Results.Read = _ => Task.FromResult(Idle); // 另一端已经取消
        s.Clock.Advance(TimeSpan.FromSeconds(12));
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal(Idle, s.Store.SpeakerSleep);
        Assert.Equal(3, s.Results.Reads.Count);
        Assert.Single(s.Results.Writes);
        Assert.Empty(s.Results.Pauses);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task LateReplyCannotCrossAnOutputOrAccountChange(bool changeAccount)
    {
        using var s = new Scene();
        var slow = new TaskCompletionSource<SpeakerSleepReply>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Results.Read = _ => slow.Task;
        await s.Store.SelectOutputTargetAsync(A);
        var pending = s.Store.RefreshSpeakerSleepAsync();
        if (changeAccount) await s.Store.ResetAccountAsync();
        else await s.Store.SelectOutputTargetAsync(B);
        Assert.Null(s.Store.SpeakerSleep);
        s.Store.SetHomeControlAllowed(true);
        await s.Store.SelectOutputTargetAsync(changeAccount ? A : B);
        s.Results.Read = _ => Task.FromResult(Idle);
        await s.Store.RefreshSpeakerSleepAsync();
        slow.SetResult(Active);
        await pending;
        Assert.Equal(Idle, s.Store.SpeakerSleep);
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, 0, Active));
        s.Store.CancelSleep();
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task LateWriteCannotChangeTheDisplayedStatusOfAnotherOutput()
    {
        using var s = new Scene();
        var slow = new TaskCompletionSource<SpeakerSleepReply>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Results.Read = _ => Task.FromResult(Idle);
        s.Results.Write = (_, _, _) => slow.Task;
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        var pending = s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!);
        await s.Store.SelectOutputTargetAsync(B);
        await s.Store.RefreshSpeakerSleepAsync();
        slow.SetResult(Active);
        Assert.Null(await pending);
        Assert.Equal(Idle, s.Store.SpeakerSleep);
        Assert.Equal((A.Id, 15, "0"), Assert.Single(s.Results.Writes));
    }

    [Theory]
    [InlineData(false, false, false)]
    [InlineData(true, false, false)]
    [InlineData(false, true, false)]
    [InlineData(false, false, true)]
    public async Task OldServerOnlyPausesOriginalTakenOverDevice(bool cancel, bool upgrade, bool revoke)
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!));
        if (cancel)
            Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 0, s.Store.SpeakerSleep!));
        await s.Store.SelectOutputTargetAsync(B);
        Assert.Null(s.Store.ClientSleepRemainingFor(B));
        Assert.False(s.Store.CancelClientSleepFor(B));
        if (upgrade) s.Results.Read = _ => Task.FromResult(Active);
        if (revoke) s.Results.Outputs = [A with { CanTakeOverSpeaker = false }, B];
        s.Now = s.Now.AddMinutes(15);
        await s.Store.CheckSleepAsync();
        if (cancel || upgrade || revoke) Assert.Empty(s.Results.Pauses);
        else Assert.Equal(A.Id, Assert.Single(s.Results.Pauses));
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task UpgradeFoundAtLegacyDeadlineLocksOutFallbackAcrossSpeakers()
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.True(s.Store.ScheduleSleep(A, s.Now));
        await s.Store.SelectOutputTargetAsync(B);
        await s.Store.RefreshSpeakerSleepAsync();
        var shown = s.Store.SpeakerSleep!;
        s.Results.Read = _ => Task.FromResult(Idle);
        await s.Store.CheckSleepAsync();
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(B, 15, shown));
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.RefreshSpeakerSleepAsync(force: true);
        Assert.Equal(SpeakerSleepResult.Unconfirmed, s.Store.SpeakerSleep!.Result);
        Assert.False(s.Store.ScheduleSleep(B, s.Now));
        Assert.Empty(s.Results.Pauses);
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task LegacyPauseInFlightCanBeCancelledBeforeReadingTheRun()
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!));
        var slow = new TaskCompletionSource<SpeakerSleepReply>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Results.Read = _ => slow.Task;
        s.Now = s.Now.AddMinutes(15);
        var expire = s.Store.CheckSleepAsync();
        await s.Store.CheckSleepAsync();
        Assert.Equal(2, s.Results.Reads.Count);
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 0, s.Store.SpeakerSleep!));
        slow.SetResult(Old);
        await expire;
        Assert.Empty(s.Results.Pauses);
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task LegacyTimerIsDiscardedWhenHomeControlIsWithdrawn()
    {
        using var s = new Scene();
        s.Results.Read = _ => Task.FromResult(Old);
        await s.Store.SelectOutputTargetAsync(A);
        await s.Store.RefreshSpeakerSleepAsync();
        Assert.Equal<SpeakerSleepResult?>(SpeakerSleepResult.Ok, await s.Store.ChangeSpeakerSleepAsync(A, 15, s.Store.SpeakerSleep!));
        s.Store.ForceLocalExperience();
        s.Now = s.Now.AddMinutes(15);
        await s.Store.CheckSleepAsync();
        Assert.Null(s.Store.SpeakerSleep);
        Assert.Null(s.Store.ClientSleepRemainingFor(A));
        Assert.Single(s.Results.Reads);
        Assert.Empty(s.Results.Pauses);
        Assert.Empty(s.Results.Writes);
    }

    [Fact]
    public async Task LocalAndPureListeningDoNotReadOrWriteSpeakerTimers()
    {
        using var s = new Scene();
        var local = s.Store.ActiveOutputTarget;
        Assert.True(s.Store.ScheduleSleep(local, s.Now));
        var slept = false;
        await s.Store.CheckSleepAsync(() => slept = true);
        Assert.True(slept);
        await s.Store.RefreshSpeakerSleepAsync(force: true);
        await s.Store.SelectOutputTargetAsync(A);
        s.Store.SetHomeControlAllowed(false);
        await s.Store.RefreshSpeakerSleepAsync(force: true);
        Assert.Null(await s.Store.ChangeSpeakerSleepAsync(A, 15, Idle));
        Assert.Empty(s.Results.Reads);
        Assert.Empty(s.Results.Writes);
    }

    private sealed class FakeClock : TimeProvider
    {
        private long _ticks;
        public override long TimestampFrequency => TimeSpan.TicksPerSecond;
        public override long GetTimestamp() => _ticks;
        public void Advance(TimeSpan duration) => _ticks += duration.Ticks;
    }

    private sealed class Scene : IDisposable
    {
        private readonly ITrackFerryApiClient _api = DispatchProxy.Create<ITrackFerryApiClient, FakeRequests>();
        private readonly SynthFallbackAudioEngine _audio = new();
        public FakeClock Clock { get; } = new();
        public DateTimeOffset Now = DateTimeOffset.UnixEpoch;
        public FakeRequests Results => (FakeRequests)_api;
        public PlaybackStore Store { get; }

        public Scene()
        {
            var repository = DispatchProxy.Create<IMusicRepository, FakeRequests>();
            ((FakeRequests)repository).OutputSource = Results;
            Store = new(_audio, repository, new NetworkRouteManager(), _api, () => Now) { SpeakerSleepClock = Clock };
        }

        public void Dispose()
        {
            Store.Dispose();
            _api.Dispose();
            _audio.Dispose();
        }
    }

    public class FakeRequests : PlaybackStoreTests.PlaybackStub
    {
        public FakeRequests? OutputSource;
        public IReadOnlyList<OutputTarget> Outputs = [A, B];
        public Func<string, Task<SpeakerSleepReply>> Read = _ => Task.FromResult(Idle);
        public Func<string, int, string, Task<SpeakerSleepReply>> Write = (_, _, _) => Task.FromResult(Active);
        public List<string> Reads = [];
        public List<(string Device, int Minutes, string Revision)> Writes = [];
        public List<string> Pauses = [];

        protected override object? Invoke(MethodInfo? method, object?[]? args)
        {
            switch (method!.Name)
            {
                case "get_IsSandbox": return false;
                case "get_BaseUrl": return "http://demo.invalid";
                case nameof(IMusicRepository.GetOutputTargetsAsync): return Task.FromResult(OutputSource!.Outputs);
                case nameof(ITrackFerryApiClient.GetSpeakerSleepAsync):
                    var id = (string)args![0]!;
                    Reads.Add(id);
                    return Read(id);
                case nameof(ITrackFerryApiClient.SetSpeakerSleepAsync):
                    var request = ((string)args![0]!, (int)args[1]!, (string)args[2]!);
                    Writes.Add(request);
                    return Write(request.Item1, request.Item2, request.Item3);
                case nameof(ITrackFerryApiClient.PauseSourceAsync): Pauses.Add(((OutputTarget)args![0]!).Id); break;
            }
            return base.Invoke(method, args);
        }
    }

    private sealed class FakeServer : IDisposable
    {
        private readonly HttpListener _listener = new();
        public string Url { get; }

        public FakeServer()
        {
            using var probe = new TcpListener(IPAddress.Loopback, 0);
            probe.Start();
            Url = $"http://127.0.0.1:{((IPEndPoint)probe.LocalEndpoint).Port}";
            probe.Stop();
            _listener.Prefixes.Add(Url + "/");
            _listener.Start();
        }

        public Task<HttpListenerContext> NextAsync() => _listener.GetContextAsync().WaitAsync(TimeSpan.FromSeconds(5));
        public static void Answer(HttpListenerContext context, int status, string body)
        {
            context.Response.StatusCode = status;
            context.Response.Close(Encoding.UTF8.GetBytes(body), false);
        }
        public void Dispose() => _listener.Close();
    }
}
