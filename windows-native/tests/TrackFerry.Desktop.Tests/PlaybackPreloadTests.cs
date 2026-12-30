using System.Net;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class PlaybackPreloadTests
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
        public int Lyrics;
        public Func<CancellationToken, Task<HttpResponseMessage>> Reply = _ => Task.FromResult(Audio());

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            var uri = request.RequestUri!;
            if (uri.AbsolutePath == "/api/here/audio")
            {
                Requests.Add((uri.Query, request.Headers.GetValues(Check).Single(), request.Headers.Range?.Ranges.Single().To));
                return Reply(ct);
            }
            if (uri.AbsolutePath.StartsWith("/api/client/v1/stream/"))
            {
                Streams++;
                return Task.FromResult(Audio());
            }
            if (uri.AbsolutePath.StartsWith("/api/client/v1/download/")) return Task.FromResult(Audio());
            if (uri.AbsolutePath.EndsWith("/lyrics")) Lyrics++;
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("{}") });
        }
    }

    private sealed class Player(CoreMusicRepository repo) : IAudioEngine
    {
        public bool HasCompleteSource { get; set; } = true;
        public bool RejectNextFile;
        public List<string> Opened { get; } = [];
        public int Starts;
        public double At;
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
            Opened.Add(streamUri);
            if (gaplessPreload) throw new InvalidOperationException();
            if (PlaybackCache.IsTemporary(streamUri) && RejectNextFile) throw new InvalidDataException();
            if (streamUri.StartsWith(Root))
            {
                var dest = Path.Combine(repo.StreamCacheDirectory, repo.PlaybackCache.StreamKey(track, streamUri));
                if (!File.Exists(dest + ".flac")) await repo.DownloadAuthenticatedAudioToFileAsync(streamUri, dest, null, ct);
            }
            At = 0;
        }

        public Task PlayAsync(CancellationToken ct = default) { Running = true; Starts++; return Task.CompletedTask; }
        public Task PauseAsync(CancellationToken ct = default) { Running = false; return Task.CompletedTask; }
        public Task StopAsync(CancellationToken ct = default) => PauseAsync(ct);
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
            PositionSeconds = At, DurationSeconds = 180, BufferedSeconds = 180, IsPlaying = (byte)(Running ? 1 : 0)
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

        public Scene()
        {
            Repo = new(_dir.FullName, "demo", Routes, null, Http);
            Repo.ConfigureServer(Config, new(NetworkRouteKind.LanDirect, Root, 0, 1, ""));
            Cache.Bind("demo:7");
            Configure(new());
            Audio = new(Repo);
            Store = new(Audio, Repo, Routes, () => Now);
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
}
