using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    private static readonly TrackItem First = new("101", "云", "", "林", "", "", TimeSpan.FromMinutes(3),
        "FLAC", 44100, 16, 0, null, 0, 0, false, false, false, "曲库", "");
    private static readonly TrackItem Next = First with { Id = "202", Title = "帆" };
    private static readonly TrackItem Third = First with { Id = "303", Title = "山" };
    private const string Root = "https://music.example.com";
    private const string Check = "X-TrackFerry-Preload";

    // 只为检查文件交接生成格式头与填充字节，不使用系统声卡或真实音频。
    private static byte[] Bytes()
    {
        var bytes = new byte[4096];
        "fLaC"u8.CopyTo(bytes);
        bytes[^1] = 73;
        return bytes;
    }

    private static HttpResponseMessage Audio()
    {
        var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = new ByteArrayContent(Bytes()) };
        response.Headers.Add(Check, "1");
        response.Content.Headers.ContentType = new("audio/flac");
        response.Content.Headers.ContentRange = new(0, 4095, 4096);
        response.Content.Headers.ContentLength = 4096;
        return response;
    }

    private sealed class Server : HttpMessageHandler
    {
        public List<(string Query, string Owner, long? Last)> Requests { get; } = [];
        public int Streams;
        public string? Handoff;
        public Func<HttpRequestMessage, Task<HttpResponseMessage>?>? Intercept;
        public Func<HttpResponseMessage> StreamReply = Audio;
        public int Downloads;
        public int Lyrics;
        public Func<CancellationToken, Task<HttpResponseMessage>> Reply = _ => Task.FromResult(Audio());
        public readonly List<Uri> WmaRequests = [];
        public Func<Uri, HttpResponseMessage> WmaReply = WmaResponse;
        public readonly Dictionary<string, string> JsonReplies = [];

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            if (Intercept?.Invoke(request) is { } intercepted) return intercepted;
            var uri = request.RequestUri!;
            if (uri.AbsolutePath.EndsWith("/handoff")) Handoff = request.Content!.ReadAsStringAsync(ct).GetAwaiter().GetResult();
            if (uri.Query.Contains("wma=", StringComparison.Ordinal))
            {
                WmaRequests.Add(uri);
                if (uri.AbsolutePath == "/api/here/audio")
                    Requests.Add((uri.Query, request.Headers.GetValues(Check).Single(), request.Headers.Range?.Ranges.Single().To));
                return Task.FromResult(WmaReply(uri));
            }
            if (uri.AbsolutePath == "/api/here/audio")
            {
                Requests.Add((uri.Query, request.Headers.GetValues(Check).Single(), request.Headers.Range?.Ranges.Single().To));
                return Reply(ct);
            }
            if (uri.AbsolutePath.StartsWith("/api/client/v1/stream/"))
            {
                Streams++;
                return Task.FromResult(StreamReply());
            }
            if (uri.AbsolutePath.StartsWith("/api/client/v1/download/")) { Downloads++; return Task.FromResult(Audio()); }
            if (uri.AbsolutePath.EndsWith("/lyrics")) Lyrics++;
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
                { Content = new StringContent(JsonReplies.GetValueOrDefault(uri.AbsolutePath, "{}")) });
        }
    }

    private class Player(CoreMusicRepository repo) : IAudioEngine, IWmaAudioEngine
    {
        public bool WmaSupported;
        public bool HasLocalDecoder { get; set; }
        public bool DecodeFailed;
        public bool ReadFailed;
        public bool NoOutput;
        public byte SelectedCodec;
        public bool AutoStartLoads;
        public int AutomaticWrites;
        public TaskCompletionSource? Applied;
        public Action<string>? OpenWma;
        public readonly List<Action<WmaFailure>> WmaFailures = [];
        public TaskCompletionSource? Resumed;
        public Task<bool> CanPlayWmaAsync(CancellationToken ct) => Task.FromResult(WmaSupported);
        public Task LoadWmaFileAsync(TrackItem track, string path, Action<WmaFailure> failed, CancellationToken ct)
        {
            Opened.Add(path);
            WmaFailures.Add(failed);
            OpenWma?.Invoke(path);
            At = 0;
            return Task.CompletedTask;
        }
        public bool HasCompleteSource { get; set; } = true;
        public bool RejectNextFile;
        public Func<Task>? OpeningFile;
        public Func<Task>? OpeningStream;
        public Task? Stopping;
        public List<string> Opened { get; } = [];
        public int Starts;
        public double At;
        public double Length = 180;
        public bool Running;
        public bool IsNativeBackend => false;
        public bool IsExclusiveModeActive => false;
        public WasapiOutputMode OutputMode => WasapiOutputMode.Shared;
        public bool AutoSampleRateSwitch => false;
        public string? SelectedDeviceId => null;
        public ReplayGainMode ReplayGainMode { get; set; }
        public int CrossfadeMs { get; set; }
        public event EventHandler? TrackEnded;
        public void End() => TrackEnded?.Invoke(this, EventArgs.Empty);
        public async Task LoadTrackAsync(TrackItem track, string streamUri, bool gaplessPreload = false, CancellationToken ct = default)
        {
            await OpenAsync(track, streamUri, gaplessPreload, ct);
            if (AutoStartLoads) { Running = true; AutomaticWrites++; }
        }

        public Task LoadPausedAsync(TrackItem track, string streamUri, CancellationToken ct)
            => OpenAsync(track, streamUri, false, ct);

        private async Task OpenAsync(TrackItem track, string streamUri, bool gaplessPreload, CancellationToken ct)
        {
            Opened.Add(streamUri);
            if (gaplessPreload) throw new InvalidOperationException();
            if (PlaybackCache.IsTemporary(streamUri))
            {
                if (OpeningFile is { } opening) await opening();
                if (RejectNextFile || !File.Exists(streamUri)) throw new InvalidDataException();
            }
            if (streamUri.StartsWith(Root))
            {
                var dest = Path.Combine(repo.StreamCacheDirectory, repo.PlaybackCache.StreamKey(track, streamUri));
                if (!File.Exists(dest + ".flac")) await repo.DownloadAuthenticatedAudioToFileAsync(streamUri, dest, null, ct);
                if (OpeningStream is { } wait) await wait();
            }
            At = 0;
        }

        public Task PlayAsync(CancellationToken ct = default) { Running = true; Starts++; Resumed?.TrySetResult(); return Task.CompletedTask; }
        public Task PauseAsync(CancellationToken ct = default) { Running = false; Applied?.TrySetResult(); return Task.CompletedTask; }
        public Task StopAsync(CancellationToken ct = default) { Running = false; return Stopping ?? Task.CompletedTask; }
        public Task<ulong> SeekAsync(TimeSpan position, CancellationToken ct = default)
        {
            At = position.TotalSeconds;
            return Task.FromResult(1UL);
        }
        public void SetVolume(float volume) { }
        public void ApplyDsp(EqSettings settings) { }
        public void Dispose() { }
        public Task<bool> ConfigureOutputAsync(string? id, WasapiOutputMode mode, bool auto, CancellationToken ct = default) =>
            Task.FromResult(true);
        public IReadOnlyList<AudioDeviceInfo> EnumerateDevices() => [];
        public TfAudioClockSnapshot ReadClockSnapshot() => new()
        {
            PlayedCodec = SelectedCodec,
            SourceFlags = (DecodeFailed ? AudioSourceFlags.OriginalDecodeFailed : 0)
                | (ReadFailed ? AudioSourceFlags.ReadFailed : 0) | (NoOutput ? AudioSourceFlags.AwaitingOutput : 0),
            PositionSeconds = At, DurationSeconds = Length, BufferedSeconds = Length, IsPlaying = (byte)(Running ? 1 : 0)
        };
        public bool TryCopySpectrum(Span<float> dest, out float left, out float right)
        {
            left = right = 0;
            return false;
        }
    }

    private sealed class Scene : IDisposable
    {
        private readonly DirectoryInfo _dir = Directory.CreateTempSubdirectory("tf-next-");
        public readonly Server Http = new();
        public readonly NetworkRouteManager Routes = new((_, _, _) => Task.FromResult(new PingProbeResult(false, null, null, 0)));
        public readonly ServerEndpointConfig Config = new("demo", "虚构", Root, "", "fictional");
        public readonly CoreMusicRepository Repo;
        public readonly Player Audio;
        public readonly PlaybackStore Store;
        public PlaybackCache Cache => Repo.PlaybackCache;
        public DateTimeOffset Now = DateTimeOffset.UnixEpoch;
        public PreloadConnection Network = PreloadConnection.Unmetered;
        public readonly List<string> History = [];

        public Scene(TimeProvider? time = null, Action<string>? beforeStart = null, bool seamless = false, ITrackFerryApiClient? api = null)
        {
            beforeStart?.Invoke(_dir.CreateSubdirectory("stream-cache").FullName);
            Repo = new(_dir.FullName, "demo", Routes, null, Http, time);
            Repo.ConfigureServer(Config, new(NetworkRouteKind.LanDirect, Root, 0, 1, ""));
            Cache.Bind("demo:7");
            Configure(new());
            Audio = seamless ? new SeamPlayer(Repo) : new Player(Repo);
            Store = new(Audio, Repo, Routes, api, () => Now);
            Store.LocalPlaybackStarted += item => History.Add(item.Id);
        }

        public void Configure(PreloadOptions options) => Cache.Configure(options, () => Network);
        public void Tick(double at)
        {
            Now = Now.AddSeconds(1);
            Audio.At = at;
            Store.SyncFromClock();
        }

        public void Stable(int at = 120)
        {
            for (var i = 0; i <= 4; i++) Tick(at + i);
        }

        public async Task Ready(TrackItem? next = null)
        {
            await Store.PlayQueueAsync([First, next ?? Next, Third]);
            Stable();
            await Cache.Pending;
            Assert.Equal(4096L, Cache.Usage.PendingBytes);
        }

        public void Dispose()
        {
            Store.Dispose();
            Audio.Dispose();
            Repo.Dispose();
            Http.Dispose();
            _dir.Delete(true);
        }
    }

    // 补扫使用独立的文件时钟，推进时间时同步触发到期的回调。
    private sealed class CleanupClock : TimeProvider, ITimer
    {
        private DateTimeOffset _now = new(2025, 1, 1, 0, 0, 0, TimeSpan.Zero);
        private DateTimeOffset _due;
        private Action? _tick;
        public override DateTimeOffset GetUtcNow() => _now;
        public override ITimer CreateTimer(TimerCallback callback, object? state, TimeSpan dueTime, TimeSpan period)
        {
            _tick = () => callback(state);
            Change(dueTime, period);
            return this;
        }
        public bool Change(TimeSpan dueTime, TimeSpan period)
        {
            _due = _now + dueTime;
            return true;
        }
        public void Advance(int minutes)
        {
            _now = _now.AddMinutes(minutes);
            if (_now >= _due) _tick?.Invoke();
        }
        public void Dispose() => _tick = null;
        public ValueTask DisposeAsync() { Dispose(); return ValueTask.CompletedTask; }
    }

    private static string Leftover(string directory, DateTimeOffset written, string extension)
    {
        var path = Path.Combine(directory, $"next-{Guid.NewGuid():N}{extension}");
        File.WriteAllBytes(path, Bytes());
        File.SetLastWriteTimeUtc(path, written.UtcDateTime);
        return path;
    }

    [Fact]
    public async Task QuickRestartBudgetsRecentFilesUntilTheDelayedSweepAndKeepsTheNewPrediction()
    {
        var clock = new CleanupClock();
        var now = clock.GetUtcNow();
        string old = "", recent = "", partial = "", empty = "";
        using var s = new Scene(clock, directory =>
        {
            old = Leftover(directory, now.AddMinutes(-6), ".flac");
            recent = Leftover(directory, now, ".flac");
            partial = Leftover(directory, now, ".mp3.tmp");
            empty = Leftover(directory, now, ".aac.tmp");
            File.WriteAllBytes(empty, []);
            File.SetLastWriteTimeUtc(empty, now.UtcDateTime);
        });
        Assert.False(File.Exists(old));
        Assert.Equal((8192L, 0L), s.Cache.Usage);
        await s.Store.PlayQueueAsync([First, Next]);
        s.Stable();
        await s.Cache.Pending;
        Assert.Equal(64L * 1024 * 1024 - 8192 - 1, Assert.Single(s.Http.Requests).Last);
        var ready = Assert.Single(Directory.GetFiles(s.Repo.StreamCacheDirectory, "next-*.flac"), path => path != recent);
        File.SetLastWriteTimeUtc(ready, now.AddMinutes(-10).UtcDateTime);
        clock.Advance(4);
        Assert.True(File.Exists(recent));
        Assert.True(File.Exists(partial));
        clock.Advance(1);
        Assert.False(File.Exists(recent));
        Assert.False(File.Exists(partial));
        Assert.False(File.Exists(empty));
        Assert.Equal((4096L, 0L), s.Cache.Usage);
        await s.Store.NextAsync();
        Assert.Equal(ready, s.Audio.Opened.Last());
        Assert.Equal(Bytes(), File.ReadAllBytes(ready));
    }

    [Fact]
    public async Task ManualCleanupWhileOpeningRemovesOnlyUnclaimedTemporaryFiles()
    {
        using var s = new Scene();
        await s.Ready();
        var directory = s.Repo.StreamCacheDirectory;
        var path = Assert.Single(Directory.GetFiles(directory, "next-*"));
        var orphan = Leftover(directory, DateTimeOffset.UtcNow, ".flac.tmp");
        var unrelated = Path.Combine(directory, "next-demo.flac");
        File.WriteAllBytes(unrelated, Bytes());
        s.Audio.OpeningFile = () => s.Repo.ClearCachePoolAsync();
        await s.Store.NextAsync();
        Assert.Equal(path, s.Audio.Opened.Last());
        Assert.False(File.Exists(orphan));
        Assert.Equal(Bytes(), File.ReadAllBytes(unrelated));
        var other = Leftover(directory, DateTimeOffset.UtcNow, ".ogg");
        s.Cache.Clear();
        Assert.False(File.Exists(other));
        Assert.Equal(Bytes(), File.ReadAllBytes(path));
        Assert.Equal((0L, 4096L), s.Cache.Usage);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task PickingThePreparedSongFromTheOriginalListUsesTheFile(bool disconnect)
    {
        using var s = new Scene();
        TrackItem[] list = [First, Next, Third];
        await s.Store.PlayQueueAsync(list);
        s.Stable();
        await s.Cache.Pending;
        var path = Assert.Single(Directory.GetFiles(s.Repo.StreamCacheDirectory, "next-*"));
        if (disconnect) await s.Routes.EvaluateRouteAsync();

        await s.Store.PlayQueueAsync(list, 1);
        Assert.Equal(1, s.Store.CurrentQueueIndex);
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.Equal(path, s.Audio.Opened[1]);
        Assert.Equal(Bytes(), File.ReadAllBytes(path));
        Assert.Equal(1, s.Http.Streams);
        Assert.Single(s.History);
        s.Tick(1);
        Assert.Equal(new[] { First.Id, Next.Id }, s.History);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ConsecutiveEntriesReplayTheSameCompleteFileAfterThePredictionWouldExpire(bool disconnect)
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        s.Store.EnqueueNext(Next);
        s.Stable();
        await s.Cache.Pending;
        await s.Store.NextAsync();
        var path = s.Audio.Opened[1];
        s.Stable();
        await s.Cache.Pending;
        Assert.Single(s.Http.Requests);

        s.Now = s.Now.AddMinutes(3);
        s.Network = PreloadConnection.Metered;
        if (disconnect) await s.Routes.EvaluateRouteAsync();
        await s.Store.NextAsync(isManual: false);
        s.Tick(1);
        Assert.Equal(2, s.Store.CurrentQueueIndex);
        Assert.Equal(new[] { First.Id, Next.Id, Next.Id }, s.History);
        Assert.Equal(path, s.Audio.Opened[2]);
        Assert.Equal(Bytes(), File.ReadAllBytes(path));
        Assert.Equal(1, s.Http.Streams);
        Assert.Equal((0L, 4096L), s.Cache.Usage);
        await s.Store.StopAsync();
        Assert.False(File.Exists(path));
    }

    [Theory]
    [InlineData("ready-source")]
    [InlineData("ready-expired")]
    [InlineData("owner")]
    [InlineData("source")]
    [InlineData("origin")]
    [InlineData("sources-changed")]
    [InlineData("revision")]
    [InlineData("quality")]
    [InlineData("quality-before-disconnect")]
    [InlineData("codec")]
    [InlineData("truncated")]
    [InlineData("decoder")]
    public async Task SelectingTheSameTitleRechecksTheFileAndFallsBackToTheRequestedStream(string reason)
    {
        using var s = new Scene();
        await s.Ready();
        var path = Assert.Single(Directory.GetFiles(s.Repo.StreamCacheDirectory, "next-*"));
        if (!reason.StartsWith("ready-")) await s.Store.NextAsync();
        var selected = Next;
        switch (reason)
        {
            case "ready-source":
            case "source": selected = Next with { SourceKey = "other" }; break;
            case "origin": selected = Next with { Origin = "other" }; break;
            case "ready-expired": s.Now = s.Now.AddMinutes(3); break;
            case "owner": s.Cache.Bind("demo:8"); break;
            case "sources-changed": s.Cache.SourcesChanged(); break;
            case "revision": selected = Next with { MediaRevision = "v2" }; break;
            case "quality":
            case "quality-before-disconnect":
                s.Repo.ConfigureServer(s.Config with { LanQuality = AudioQuality.Low128 });
                if (reason == "quality-before-disconnect") await s.Routes.EvaluateRouteAsync();
                break;
            case "truncated": File.WriteAllBytes(path, [0]); break;
            case "decoder": s.Audio.RejectNextFile = true; break;
        }
        var uri = await s.Repo.ResolveStreamUriAsync(selected, s.Routes.ResolveEffectiveQuality());
        if (reason == "codec")
        {
            uri += "&codec=aac";
            await s.Cache.LoadAsync(s.Audio, selected, uri, false, s.Now, () => true, CancellationToken.None);
        }
        else await s.Store.PlayQueueAsync([First, selected, Third], 1);
        if (reason == "quality-before-disconnect")
        {
            // 改过音质的临时文件已失效，断网时也没有真实流可以接替它。
            Assert.Empty(uri);
            Assert.Equal(2, s.Audio.Opened.Count);
            Assert.False(s.Audio.Running);
            Assert.True(s.Store.ShowingOfflineHint);
            Assert.Equal(1, s.Http.Streams);
        }
        else
        {
            Assert.Equal(uri, s.Audio.Opened.Last());
            Assert.Equal(2, s.Http.Streams);
        }
        Assert.Equal((0L, 0L), s.Cache.Usage);
        Assert.False(File.Exists(path));
    }

    [Fact]
    public async Task CompletedDownloadTakesPriorityWhenReplayingAndSurvivesCleanup()
    {
        using var s = new Scene();
        await s.Ready();
        await s.Store.NextAsync();
        var path = s.Audio.Opened[1];
        await s.Repo.EnqueueDownloadAsync(Next, AudioQuality.Original);
        var offline = await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Original);
        await s.Store.PlayQueueIndexAsync(1);
        Assert.Equal(offline, s.Audio.Opened.Last());
        Assert.False(File.Exists(path));
        await s.Store.StopAsync();
        await s.Repo.ClearCachePoolAsync();
        Assert.Equal(Bytes(), File.ReadAllBytes(offline));
    }

    [Fact]
    public async Task SwitchingAwayDuringARepeatWaitsForTheLastOpenToReturnBeforeDeleting()
    {
        using var s = new Scene();
        await s.Ready();
        await s.Store.NextAsync();
        var path = s.Audio.Opened[1];
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Audio.OpeningFile = () => { entered.SetResult(); return finish.Task; };
        var replay = s.Store.PlayQueueIndexAsync(1);
        try
        {
            await entered.Task.WaitAsync(TimeSpan.FromSeconds(5));
            await s.Store.PlayQueueIndexAsync(2);
            s.Cache.Clear();
            Assert.True(File.Exists(path));
        }
        finally { finish.SetResult(); }
        await replay;
        Assert.False(File.Exists(path));
        Assert.Equal(Third, s.Store.CurrentTrack);
    }

    [Fact]
    public async Task BackgroundEndStopsOnlyLocalPlaybackAndReleasesItsLastFile()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        s.Stable();
        await s.Cache.Pending;
        await s.Store.NextAsync();
        var path = s.Audio.Opened[1];
        var remote = new OutputTarget("target", "远端", OutputTargetKind.AndroidTv, "", true, false);
        await s.Store.SelectOutputTargetAsync(remote);
        Assert.True(File.Exists(path));
        var released = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Cache.Changed += () => { if (s.Cache.Usage.PlayingBytes == 0) released.TrySetResult(); };
        s.Audio.End();
        await released.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(remote, s.Store.ActiveOutputTarget);
        Assert.False(s.Audio.Running);
        Assert.False(File.Exists(path));
        Assert.Equal((0L, 0L), s.Cache.Usage);
    }

    [Fact]
    public async Task LateStopCannotReleaseAReopenedFile()
    {
        using var s = new Scene();
        await s.Ready();
        await s.Store.NextAsync();
        var path = s.Audio.Opened[1];
        var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Audio.Stopping = finish.Task;
        var stopping = s.Store.StopAsync();
        await s.Store.PlayQueueIndexAsync(1);
        finish.SetResult();
        await stopping;
        Assert.Equal(path, s.Audio.Opened[2]);
        Assert.True(s.Audio.Running);
        Assert.Equal(Bytes(), File.ReadAllBytes(path));
        Assert.Equal((0L, 4096L), s.Cache.Usage);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task NormalAdvanceUsesTheWholeFileOnceEvenWhenDisconnected(bool disconnect)
    {
        using var s = new Scene();
        await s.Ready();
        Assert.Equal(new[] { First.Id }, s.History);
        Assert.Single(s.Audio.Opened);
        Assert.Equal(1, s.Audio.Starts);
        Assert.Equal(1, s.Http.Lyrics);
        var request = Assert.Single(s.Http.Requests);
        Assert.Equal("?track=202", request.Query);
        Assert.Equal("demo:7", request.Owner);
        Assert.Equal(64L * 1024 * 1024 - 1, request.Last);

        if (disconnect) await s.Routes.EvaluateRouteAsync();
        var switched = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Store.PropertyChanged += (_, args) =>
        {
            if (args.PropertyName == nameof(PlaybackStore.IsSwitchingTrack) && !s.Store.IsSwitchingTrack)
                switched.TrySetResult();
        };
        s.Audio.End();
        await switched.Task.WaitAsync(TimeSpan.FromSeconds(5));
        s.Tick(1);
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.Equal(new[] { First.Id, Next.Id }, s.History);
        Assert.Equal(2, s.Audio.Starts);
        Assert.Equal(1, s.Http.Streams);
        Assert.Equal(Bytes(), File.ReadAllBytes(s.Audio.Opened[1]));
        Assert.Equal((0L, 4096L), s.Cache.Usage);
        s.Cache.Clear();
        s.Configure(new(PreloadNetwork.Off));
        await s.Repo.ClearCachePoolAsync();
        Assert.True(File.Exists(s.Audio.Opened[1]));
        await s.Store.StopAsync();
        Assert.False(File.Exists(s.Audio.Opened[1]));
    }

    [Fact]
    public async Task WeakNetworkStartsEarlierButWaitsForTheCurrentFileAndAvoidsOrdinaryOnlineResolution()
    {
        using var s = new Scene();
        var online = Next with { Id = "online:fiction:42", SourceKey = "fiction" };
        await s.Store.PlayQueueAsync([First, online]);
        s.Stable(65);
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        s.Configure(new(Weak: true, LimitMb: 32));
        s.Audio.HasCompleteSource = false;
        s.Tick(70);
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        s.Audio.HasCompleteSource = true;
        s.Tick(71);
        await s.Cache.Pending;
        var request = Assert.Single(s.Http.Requests);
        Assert.Equal("?preload_online=fiction%3A42", request.Query);
        Assert.Equal(32L * 1024 * 1024 - 1, request.Last);
        await s.Store.PlayQueueIndexAsync(1);
        Assert.Equal(Bytes(), File.ReadAllBytes(s.Audio.Opened[1]));
        Assert.Equal(1, s.Http.Streams);
    }

    [Theory]
    [InlineData("clear")]
    [InlineData("account")]
    [InlineData("server")]
    [InlineData("queue")]
    [InlineData("rebuild")]
    [InlineData("shuffle")]
    [InlineData("repeat")]
    [InlineData("select")]
    [InlineData("quality")]
    [InlineData("source")]
    [InlineData("pause")]
    [InlineData("stall")]
    [InlineData("seek")]
    [InlineData("bar")]
    [InlineData("sleep")]
    [InlineData("output")]
    [InlineData("off")]
    [InlineData("disconnect")]
    [InlineData("dispose")]
    public async Task InterruptedRequestCannotPublishOrChangePlayback(string operation)
    {
        using var s = new Scene();
        var arrived = new TaskCompletionSource<CancellationToken>(TaskCreationOptions.RunContinuationsAsynchronously);
        var late = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Http.Reply = ct => { arrived.SetResult(ct); return late.Task; };
        await s.Store.PlayQueueAsync([First, Next, Third]);
        s.Stable();
        var pending = s.Cache.Pending;
        var cancellation = await arrived.Task.WaitAsync(TimeSpan.FromSeconds(5));
        var cancelled = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var registration = cancellation.Register(() => cancelled.TrySetResult());
        switch (operation)
        {
            case "clear": s.Cache.Clear(); break;
            case "account": await s.Store.ResetAccountAsync(); break;
            case "server": s.Repo.ConfigureServer(s.Config with { ServerId = "other" }); break;
            case "queue": s.Store.MoveUpcoming(1, 2); break;
            case "rebuild": await s.Store.PlayQueueAsync([First, Next, Third], 1); break;
            case "shuffle": s.Store.PlaybackMode = PlaybackMode.Shuffle; break;
            case "repeat": s.Store.PlaybackMode = PlaybackMode.RepeatOne; break;
            case "select": await s.Store.PlayQueueIndexAsync(2); break;
            case "quality": s.Repo.ConfigureServer(s.Config with { LanQuality = AudioQuality.Low128 }); break;
            case "source": s.Cache.SourcesChanged(); break;
            case "pause": await s.Store.TogglePlayPauseAsync(); break;
            case "stall": s.Tick(124); break;
            case "seek": s.Store.BeginScrub(50); break;
            case "bar": s.Store.SetBarScrubbing(true); break;
            case "sleep": s.Store.SleepUntil = s.Now.AddSeconds(10); break;
            case "output": await s.Store.SelectOutputTargetAsync(new("target", "远端", OutputTargetKind.AndroidTv, "", true, false)); break;
            case "off": s.Configure(new(PreloadNetwork.Off)); break;
            case "disconnect": await s.Routes.EvaluateRouteAsync(); break;
            case "dispose": s.Store.Dispose(); break;
        }
        var before = (s.Store.CurrentTrack, s.Audio.Starts, s.Store.IsPlaying);
        s.Stable(125);
        Assert.Same(pending, s.Cache.Pending);
        try { await cancelled.Task.WaitAsync(TimeSpan.FromSeconds(5)); }
        finally { late.SetResult(Audio()); }
        await pending;
        Assert.True(cancellation.IsCancellationRequested);
        Assert.Single(s.Http.Requests);
        Assert.Equal((0L, 0L), s.Cache.Usage);
        Assert.Empty(Directory.EnumerateFiles(s.Repo.StreamCacheDirectory, "next-*"));
        Assert.Equal(before, (s.Store.CurrentTrack, s.Audio.Starts, s.Store.IsPlaying));
    }

    [Fact]
    public async Task ClearWhileWritingCancelsThePartialFileWithoutRepopulatingIt()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        long observed = 0;
        s.Cache.Changed += () =>
        {
            if (observed != 0 || s.Cache.Usage.PendingBytes <= 0) return;
            observed = s.Cache.Usage.PendingBytes;
            s.Cache.Clear();
        };
        s.Http.Reply = _ =>
        {
            var response = Audio();
            response.StatusCode = HttpStatusCode.OK;
            var body = new byte[512 * 1024];
            Bytes().CopyTo(body, 0);
            response.Content = new ByteArrayContent(body);
            response.Content.Headers.ContentType = new("audio/flac");
            return Task.FromResult(response);
        };
        s.Stable();
        await s.Cache.Pending;
        Assert.InRange(observed, 1L, 512 * 1024 - 1L);
        s.Tick(125);
        await s.Cache.Pending;
        Assert.Single(s.Http.Requests);
        Assert.Equal((0L, 0L), s.Cache.Usage);
        Assert.Empty(Directory.EnumerateFiles(s.Repo.StreamCacheDirectory, "next-*"));
        Assert.True(s.Store.IsPlaying);
    }

    [Theory]
    [InlineData("legacy")]
    [InlineData("huge")]
    [InlineData("missing")]
    [InlineData("short")]
    [InlineData("extra")]
    [InlineData("partial")]
    [InlineData("encoding")]
    [InlineData("not-audio")]
    [InlineData("invalid")]
    [InlineData("network")]
    public async Task UnsafeOrFailedPreloadLeavesOnlyTheNormalStream(string kind)
    {
        using var s = new Scene();
        s.Http.Reply = _ =>
        {
            if (kind == "network") throw new HttpRequestException();
            var response = Audio();
            var h = response.Content.Headers;
            switch (kind)
            {
                case "legacy": response.Headers.Remove(Check); break;
                case "huge": h.ContentLength = 128L * 1024 * 1024; break;
                case "missing": h.ContentLength = null; break;
                case "partial": h.ContentRange = new(0, 4095, 9999); break;
                case "short": h.ContentRange = new(0, 4999, 5000); h.ContentLength = 5000; break;
                case "extra": h.ContentRange = new(0, 2047, 2048); h.ContentLength = 2048; break;
                case "encoding": h.ContentEncoding.Add("gzip"); break;
                case "not-audio": h.ContentType = new("text/html"); break;
                case "invalid":
                    response.Content = new ByteArrayContent(new byte[4096]);
                    response.Content.Headers.ContentType = new("audio/flac");
                    response.StatusCode = HttpStatusCode.OK;
                    break;
            }
            return Task.FromResult(response);
        };
        await s.Store.PlayQueueAsync([First, Next]);
        s.Stable();
        await s.Cache.Pending;
        s.Tick(125);
        await s.Cache.Pending;
        Assert.Single(s.Http.Requests);
        Assert.Empty(Directory.EnumerateFiles(s.Repo.StreamCacheDirectory, "next-*"));
        Assert.Equal((0L, 0L), s.Cache.Usage);
        Assert.Equal(First, s.Store.CurrentTrack);
        Assert.Empty(s.Store.StatusBanner);
        await s.Store.NextAsync();
        Assert.Equal(Next, s.Store.CurrentTrack);
        Assert.Equal(2, s.Http.Streams);
        Assert.True(s.Store.IsPlaying);
    }

    [Theory]
    [InlineData("expired")]
    [InlineData("decoder")]
    [InlineData("changed")]
    [InlineData("cleared")]
    [InlineData("truncated")]
    public async Task StaleOrUnreadableFileFallsBackWithoutSkipping(string reason)
    {
        using var s = new Scene();
        await s.Ready();
        switch (reason)
        {
            case "expired": s.Now = s.Now.AddMinutes(5); break;
            case "decoder": s.Audio.RejectNextFile = true; break;
            case "changed": s.Store.MoveUpcoming(1, 2); break;
            case "cleared":
                s.Cache.Clear();
                s.Stable(126);
                await s.Cache.Pending;
                Assert.Single(s.Http.Requests);
                break;
            case "truncated":
                File.WriteAllBytes(Directory.GetFiles(s.Repo.StreamCacheDirectory, "next-*").Single(), [0]);
                break;
        }
        await s.Store.NextAsync();
        Assert.Equal(reason == "changed" ? Third : Next, s.Store.CurrentTrack);
        Assert.Equal(2, s.Http.Streams);
        Assert.Equal(2, s.Audio.Starts);
        Assert.Empty(s.Store.StatusBanner);
        Assert.Equal((0L, 0L), s.Cache.Usage);
    }

    [Fact]
    public async Task OfflineAndOrdinaryHitsDoNotStartNetworkWorkAndClearPreservesActiveFiles()
    {
        using var s = new Scene();
        await s.Repo.EnqueueDownloadAsync(Next, AudioQuality.Original);
        var offline = await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Original);
        await s.Store.PlayQueueAsync([First, Next, Third]);
        s.Stable();
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        var current = Directory.GetFiles(s.Repo.StreamCacheDirectory, "*.flac").Single();
        await s.Repo.ClearCachePoolAsync();
        Assert.True(File.Exists(current));
        await s.Store.NextAsync();
        Assert.Equal(offline, s.Audio.Opened[1]);
        var third = await s.Repo.ResolveStreamUriAsync(Third, AudioQuality.Original);
        var cached = Path.Combine(s.Repo.StreamCacheDirectory, s.Cache.StreamKey(Third, third) + ".flac");
        File.WriteAllBytes(cached, Bytes());
        s.Stable();
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        await s.Repo.ClearCachePoolAsync();
        Assert.True(File.Exists(offline));
        Assert.False(File.Exists(cached));
        Assert.False(File.Exists(current));
    }

    [Fact]
    public async Task DeviceSettingsRoundTripRespectMeteredUnknownAndLosslessRestrictions()
    {
        Assert.Equal(new PreloadOptions(), JsonSerializer.Deserialize<PreloadOptions>("{}")!.Sanitized());
        Assert.Equal(new PreloadOptions(), new PreloadOptions((PreloadNetwork)99, false, -1).Sanitized());
        var all = new PreloadOptions(PreloadNetwork.All, true, 128);
        Assert.Equal(all, JsonSerializer.Deserialize<PreloadOptions>(JsonSerializer.Serialize(all)));
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        s.Network = PreloadConnection.Unknown;
        s.Stable();
        await s.Cache.Pending;
        s.Network = PreloadConnection.Metered;
        s.Tick(125);
        await s.Cache.Pending;
        s.Configure(all);
        s.Tick(126);
        await s.Cache.Pending;
        await s.Repo.UpdateCachePolicyAsync(1024L * 1024 * 1024, false);
        s.Network = PreloadConnection.Restricted;
        s.Tick(127);
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        s.Network = PreloadConnection.Unknown;
        s.Tick(128);
        await s.Cache.Pending;
        Assert.Equal(128L * 1024 * 1024 - 1, Assert.Single(s.Http.Requests).Last);
    }

    [Theory]
    [InlineData("repeat")]
    [InlineData("end")]
    [InlineData("shuffle-end")]
    [InlineData("sleep")]
    [InlineData("restricted")]
    [InlineData("name")]
    [InlineData("same")]
    [InlineData("off")]
    public async Task DoesNotGuessAnUncertainOrForbiddenNextSong(string state)
    {
        using var s = new Scene();
        var second = state switch
        {
            "name" => Next with { Id = "online:name:帆" },
            "same" => First,
            "restricted" => Next with { Restricted = true },
            _ => Next
        };
        if (state == "off") s.Configure(new(PreloadNetwork.Off));
        await s.Store.PlayQueueAsync(state == "restricted" ? [First, second] : [First, second, Third],
            state is "end" or "shuffle-end" ? 2 : 0);
        if (state == "repeat") s.Store.PlaybackMode = PlaybackMode.RepeatOne;
        if (state == "shuffle-end") s.Store.PlaybackMode = PlaybackMode.Shuffle;
        if (state == "sleep") s.Store.SleepUntil = s.Now.AddSeconds(40);
        s.Stable();
        await s.Cache.Pending;
        Assert.Empty(s.Http.Requests);
        Assert.Single(s.Audio.Opened);
    }

    [Fact]
    public async Task MovingTheNextItemReplacesThePredictionAndPlayingBytesReduceAvailableSpace()
    {
        using var s = new Scene();
        await s.Ready();
        s.Store.MoveUpcoming(2, 1);
        Assert.Equal((0L, 0L), s.Cache.Usage);
        s.Stable(125);
        await s.Cache.Pending;
        Assert.Equal("?track=303", s.Http.Requests.Last().Query);
        await s.Store.NextAsync();
        Assert.Equal(Third, s.Store.CurrentTrack);
        s.Stable();
        await s.Cache.Pending;
        Assert.Equal("?track=202", s.Http.Requests.Last().Query);
        Assert.Equal(64L * 1024 * 1024 - 4096 - 1, s.Http.Requests.Last().Last);
        Assert.Equal((4096L, 4096L), s.Cache.Usage);
        s.Cache.Clear();
        Assert.Equal((0L, 4096L), s.Cache.Usage);
        Assert.Equal(Bytes(), File.ReadAllBytes(s.Audio.Opened.Last()));
    }

    [Fact]
    public async Task RouteQualityIsUsedAndAnOlderCompletedFileCannotCrossAccounts()
    {
        using var s = new Scene();
        s.Repo.ConfigureServer(s.Config with { LanQuality = AudioQuality.Standard192 });
        await s.Ready();
        Assert.Equal("?track=202&kbps=192", Assert.Single(s.Http.Requests).Query);
        s.Cache.Bind("demo:8");
        await s.Store.NextAsync();
        Assert.Equal(2, s.Http.Streams);
        Assert.Empty(Directory.EnumerateFiles(s.Repo.StreamCacheDirectory, "next-*"));
    }

    [Fact]
    public async Task IdentityIncludesSourceRevisionQualityCodecAndOwnerButIgnoresTransientQueries()
    {
        using var s = new Scene();
        var uri = await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Original);
        var key = s.Cache.StreamKey(Next, uri);
        Assert.Equal(key, s.Cache.StreamKey(Next, uri + "&expires=1"));
        Assert.NotEqual(key, s.Cache.StreamKey(Next with { Origin = "alternate" }, uri));
        Assert.NotEqual(key, s.Cache.StreamKey(Next with { MediaRevision = "v2" }, uri));
        Assert.NotEqual(key, s.Cache.StreamKey(Next with { SourceKey = "other" }, uri));
        Assert.NotEqual(key, s.Cache.StreamKey(Next, uri + "&codec=aac"));
        Assert.NotEqual(key, s.Cache.StreamKey(Next, await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Low128)));
        s.Cache.Bind("demo:8");
        Assert.NotEqual(key, s.Cache.StreamKey(Next, uri));
        s.Cache.Bind("other:7");
        Assert.NotEqual(key, s.Cache.StreamKey(Next, uri));
    }

    [Fact]
    public async Task PauseAfterSongWinsOverRepeatAndSurvivesPauseAndResume()
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        s.Store.PlaybackMode = PlaybackMode.RepeatOne;
        Assert.True(s.Store.PauseAfterCurrent());
        await s.Store.TogglePlayPauseAsync();
        await s.Store.TogglePlayPauseAsync();
        s.Audio.End();
        Assert.False(s.Audio.Running);
        Assert.False(s.Store.PauseAtEnd);
        Assert.Equal(First.Id, s.Store.CurrentTrack?.Id);
        await s.Store.TogglePlayPauseAsync();
        Assert.True(s.Audio.Running);
        Assert.True(s.Store.PauseAfterCurrent());
        await s.Store.NextAsync();
        Assert.False(s.Store.PauseAtEnd);
        Assert.Equal(Next.Id, s.Store.CurrentTrack?.Id);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task ReplacingLocalQueueOnlyCancelsEndOfSongSleep(bool atEnd)
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        if (atEnd) Assert.True(s.Store.PauseAfterCurrent());
        else s.Store.ScheduleSleep(s.Store.ActiveOutputTarget, s.Now.AddMinutes(15));

        await s.Store.PlayQueueAsync([Next, Third]);
        Assert.True(s.Audio.Running);
        Assert.False(s.Store.PauseAtEnd);
        s.Now = s.Now.AddMinutes(15);
        await s.Store.CheckSleepAsync();
        Assert.Equal(atEnd, s.Audio.Running);
        Assert.Null(s.Store.SleepTargetName);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task SleepRemainsOnBackgroundDesktop(bool atEnd)
    {
        using var s = new Scene();
        await s.Store.PlayQueueAsync([First, Next]);
        var local = s.Store.ActiveOutputTarget;
        if (atEnd) Assert.True(s.Store.PauseAfterCurrent());
        else s.Store.ScheduleSleep(local, s.Now.AddMinutes(1));
        var other = new OutputTarget("mock", "虚构设备", OutputTargetKind.XiaoAiSpeaker, "", true, false);
        await s.Store.SelectOutputTargetAsync(other);
        Assert.False(s.Store.PauseAfterCurrent());
        if (atEnd) s.Audio.End();
        else { s.Now = s.Now.AddMinutes(1); await s.Store.CheckSleepAsync(); }
        Assert.False(s.Audio.Running);
        Assert.Equal(other, s.Store.ActiveOutputTarget);
        await s.Store.SelectOutputTargetAsync(local);
        Assert.False(s.Store.IsPlaying);
        Assert.Equal(First.Id, s.Store.CurrentTrack?.Id);
        s.Store.ScheduleSleep(local, s.Now.AddMinutes(1));
        await s.Store.ResetAccountAsync();
        Assert.Null(s.Store.SleepTargetName);
    }

    [Theory]
    [InlineData(PreloadConnection.Metered)]
    [InlineData(PreloadConnection.Unknown)]
    [InlineData(PreloadConnection.Restricted)]
    public async Task ManualLosslessDownloadWaitsForUnmeteredAndKeepsVersion(PreloadConnection connection)
    {
        using var s = new Scene();
        s.Network = connection;
        var track = Next with { MediaRevision = "v1" };
        var result = await s.Repo.EnqueueDownloadAsync(track, AudioQuality.Original);
        Assert.StartsWith("Failed", result.Status);
        await s.Repo.DownloadSelectionAsync([track]);
        Assert.Equal(0, s.Http.Downloads);
        var pending = s.Repo.FailedDownloads();
        Assert.Equal(2, pending.Count);
        s.Network = PreloadConnection.Unmetered;
        var retry = await s.Repo.RetryDownloadAsync(pending.Single(d => !d.ForPlayback));
        Assert.Equal("Completed", retry.Status);
        Assert.True(File.Exists(await s.Repo.ResolveStreamUriAsync(track, AudioQuality.Original)));
        Assert.False(File.Exists(await s.Repo.ResolveStreamUriAsync(track with { MediaRevision = "v2" }, AudioQuality.Original)));
        s.Cache.Bind("demo:8");
        Assert.Empty(s.Repo.FailedDownloads());
        Assert.Throws<InvalidOperationException>(() => { _ = s.Repo.RetryDownloadAsync(pending[0]); });
    }

    [Fact]
    public async Task BitrateRequestRejectsLosslessFallbackOnMeteredNetwork()
    {
        using var s = new Scene();
        s.Network = PreloadConnection.Metered;
        var result = await s.Repo.EnqueueDownloadAsync(First, AudioQuality.Standard192);
        Assert.Equal(1, s.Http.Downloads);
        Assert.StartsWith("Failed", result.Status);
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        await s.Repo.UpdateCachePolicyAsync(1L << 30, false);
        Assert.Equal("Completed", (await s.Repo.RetryDownloadAsync(Assert.Single(s.Repo.FailedDownloads()))).Status);
    }

    [Fact]
    public async Task LibraryRowExpandsBeyondLoadedRowsAndFilterPreview()
    {
        using var s = new Scene();
        s.Http.JsonReplies["/api/client/v1/library/sync"] = JsonSerializer.Serialize(new
        {
            version = 2, full_sync = true, has_more = false,
            tracks = Enumerable.Range(1, 521).Select(id => new
            {
                id, title = $"曲目 {id}", artist = id % 2 == 0 ? "海风" : "山风", duration_ms = 180000, format = "flac"
            })
        });
        Assert.True(await s.Repo.SyncLibraryNowAsync());
        var firstPage = await s.Repo.GetLibraryPageAsync(null, 80);
        var selected = firstPage.Rows.Single(t => t.Id == "80");
        Assert.True(await s.Store.PlayLibraryAsync(s.Repo, start: selected, hint: 2));
        Assert.Equal(521, s.Store.QueueTotalCount);
        Assert.Equal("80", s.Store.CurrentTrack?.Id);
        await s.Store.NextAsync();
        Assert.Equal("81", s.Store.CurrentTrack?.Id);
        Assert.True(await s.Store.PlayLibraryAsync(s.Repo, start: selected, hint: 79, filter: "海风"));
        Assert.Equal(260, s.Store.QueueTotalCount);
        var last = Assert.Single(await s.Store.SearchQueueAsync("曲目 520", default));
        await s.Store.JumpAsync(last, default);
        Assert.Equal("520", s.Store.CurrentTrack?.Id);
        Assert.Equal(259, s.Store.QueuePageOffset + s.Store.CurrentQueueIndex);
        Assert.Equal(260, (await s.Store.PlaylistQueueAsync(default)).Count);
        var page = await s.Repo.GetAllTracksPageAsync(2, "name");
        Assert.True(page.FromMirror);
        Assert.Equal("51", page.Items[0].Id);
    }
}
