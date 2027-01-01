using System.Reflection;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class PlaybackStoreTests
{
    [Fact]
    public async Task RecentHistoryOnlyIncludesAudibleLocalStartsAndSeparatesAccounts()
    {
        using var audio = new SynthFallbackAudioEngine();
        var repository = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repository, new NetworkRouteManager());
        var tracks = (await repository.GetLibraryTracksAsync()).Take(3).ToArray();
        var started = new List<TrackItem>();
        store.LocalPlaybackStarted += started.Add;
        await store.PrepareQueueAsync(tracks);
        store.SyncFromClock();
        Assert.Empty(started);
        await store.PlayQueueAsync(tracks);
        store.SyncFromClock();
        store.SyncFromClock();
        await store.TogglePlayPauseAsync();
        await store.TogglePlayPauseAsync();
        store.SyncFromClock();
        Assert.Single(started);
        var root = Directory.CreateTempSubdirectory("tf-history-");
        try
        {
            var history = new ListeningHistory(root.FullName);
            var identity = ClientMeInfo.DefaultAdmin with { ServerId = "demo", ExperienceMode = "local_player" };
            history.Bind(identity);
            var heard = started[0] with { CoverUri = "https://demo.invalid/api/client/v1/cover/mock?token=unused" };
            await history.AddAsync(heard, DateTimeOffset.UtcNow);
            await history.AddAsync(heard, DateTimeOffset.UtcNow);
            Assert.Single(history.Items);
            Assert.DoesNotContain("demo.invalid", File.ReadAllText(root.GetFiles("*.json").Single().FullName));
            Assert.Equal("https://new.invalid/api/client/v1/cover/mock", history.Items[0].Track("https://new.invalid").CoverUri);
            history.Bind(identity with { User = identity.User with { Id = 2 } });
            Assert.Empty(history.Items);
            history.Bind(identity with { ServerId = "other" });
            Assert.Empty(history.Items);
            history.Bind(identity);
            Assert.Single(history.Items);
            await history.ClearAsync();
            Assert.Empty(history.Items);
            store.SyncFromClock();
            Assert.Single(started);
            Assert.Equal(tracks, store.Queue);
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public async Task EnteringLocalPlayerRestoresOnlyTheEngineAndRejectsStaleRemoteActions()
    {
        using var audio = new SynthFallbackAudioEngine();
        var repository = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repository, new NetworkRouteManager());
        var speaker = (await repository.GetOutputTargetsAsync()).First(target => target.Kind == OutputTargetKind.XiaoAiSpeaker);
        var tracks = (await repository.GetLibraryTracksAsync()).Take(3).ToArray();
        await store.PlayQueueAsync(tracks, 1, "fictional", TimeSpan.FromSeconds(12));
        await store.SelectOutputTargetAsync(speaker);
        store.ForceLocalExperience();
        Assert.Equal(OutputTargetKind.LocalDesktop, store.ActiveOutputTarget.Kind);
        Assert.True(store.IsPlaying);
        Assert.True(store.PositionSeconds >= 12);
        Assert.Equal(tracks[1], store.CurrentTrack);
        Assert.Equal(tracks, store.Queue);
        Assert.Equal("fictional", store.ActivePlaylistId);
        await store.SelectOutputTargetAsync(speaker);
        Assert.False(await store.HandoffCurrentToTargetAsync(speaker));
        Assert.False(await store.PushQueueToTargetAsync(speaker, tracks));
        Assert.Equal(OutputTargetKind.LocalDesktop, store.ActiveOutputTarget.Kind);
        Assert.NotEqual(0, audio.ReadClockSnapshot().IsPlaying);
        store.SetHomeControlAllowed(true);
        await store.SelectOutputTargetAsync(speaker);
        Assert.Equal(speaker, store.ActiveOutputTarget);
    }

    [Fact]
    public async Task OrderedListPlaysOnceInItsOrderAndScrubCanBeCanceled()
    {
        using var audio = new SynthFallbackAudioEngine();
        var repository = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repository, new NetworkRouteManager());
        var tracks = (await repository.GetLibraryTracksAsync()).Take(3).ToArray();
        while (store.PlaybackMode != PlaybackMode.Shuffle) store.CyclePlaybackMode();
        await store.PlayQueueAsync(tracks, 1, ordered: true);
        Assert.Equal(PlaybackMode.Sequential, store.PlaybackMode);
        Assert.Equal(tracks, store.Queue);
        Assert.Equal(tracks[1], store.CurrentTrack);
        store.BeginScrub(30);
        Assert.Equal(30, store.DisplayedPositionSeconds);
        store.CancelScrub();
        Assert.NotEqual(30, store.DisplayedPositionSeconds);
    }

    [Fact]
    public void SourceCatalogIsClearedForAnotherAccount()
    {
        SourceNames.LearnSource("subsonic-fictional", "虚构服务器", "navidrome", "data:image/png;base64,AA==");
        SourceNames.Clear();
        Assert.Null(SourceNames.LabelOf("subsonic-fictional"));
        Assert.Null(SourceNames.BadgeOf("subsonic-fictional"));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task FavoriteChangeKeepsCurrentTrackAndQueueInSync(bool missing)
    {
        using var engine = new SynthFallbackAudioEngine();
        var repository = new SandboxMusicRepository();
        using var store = new PlaybackStore(engine, repository, new NetworkRouteManager());
        var tracks = await repository.GetLibraryTracksAsync();
        var track = missing ? tracks[0] with { Id = "missing-pick", IsFavorite = false } : tracks[0];
        await store.PrepareQueueAsync([track, tracks[1], track]);
        var changes = new List<bool>();
        store.PropertyChanged += (_, args) =>
        {
            if (args.PropertyName == nameof(PlaybackStore.CurrentTrack))
                changes.Add(store.CurrentTrack!.IsFavorite);
        };

        var error = await store.ToggleCurrentFavoriteAsync();
        var expected = missing ? track.IsFavorite : !track.IsFavorite;
        Assert.Equal(missing, error != null);
        Assert.Equal(expected, store.CurrentTrack!.IsFavorite);
        Assert.Equal(expected, store.Queue[0].IsFavorite);
        Assert.Equal(expected, store.Queue[2].IsFavorite);
        Assert.Equal(tracks[1].IsFavorite, store.Queue[1].IsFavorite);
        Assert.Equal(!track.IsFavorite, changes[0]);
        Assert.Equal(expected, changes[^1]);
        Assert.False(store.IsPlaying);
    }

    [Fact]
    public async Task PlayQueue_OptimisticUpdates_AndTracksClock()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        var router = new NetworkRouteManager();
        using var store = new PlaybackStore(engine, repo, router);

        var tracks = await repo.GetLibraryTracksAsync();
        await store.PlayQueueAsync(tracks, 0);

        Assert.Equal(tracks[0].Id, store.CurrentTrack?.Id);
        Assert.True(store.IsPlaying);
        Assert.Equal(tracks.Count, store.Queue.Count);

        await store.TogglePlayPauseAsync();
        Assert.False(store.IsPlaying);
    }

    [Fact]
    public async Task Seek_HoldsPreviewDuring300msWindow_AndRevertsOnTimeout()
    {
        var fakeNow = new DateTimeOffset(2026, 12, 9, 12, 0, 0, TimeSpan.Zero);
        using var engine = new SynthFallbackAudioEngine
        {
            // 故意延迟底层 Seek 确认，测试 300ms 超时校正
            SimulatedSeekDelayMs = 600,
        };
        var repo = new SandboxMusicRepository();
        var router = new NetworkRouteManager();
        using var store = new PlaybackStore(engine, repo, router, () => fakeNow);

        var tracks = await repo.GetLibraryTracksAsync();
        await store.PlayQueueAsync(tracks, 0);
        await store.TogglePlayPauseAsync(); // 暂停在 0s 附近便于断言

        store.BeginScrub(95.0);
        Assert.True(store.IsUserScrubbing);
        Assert.Equal(95.0, store.DisplayedPositionSeconds, 1);

        var seekTask = store.CommitSeekAsync(TimeSpan.FromSeconds(95.0));

        // 150ms 内未超时：应保持乐观目标 95s，绝不弹回 0s
        fakeNow = fakeNow.AddMilliseconds(150);
        store.SyncFromClock();
        Assert.True(store.HasPendingSeek);
        Assert.Equal(95.0, store.DisplayedPositionSeconds, 1);

        // 超过 300ms 底层仍未确认：按底层实际时钟回退
        fakeNow = fakeNow.AddMilliseconds(200);
        store.SyncFromClock();
        Assert.False(store.HasPendingSeek);
        Assert.True(store.DisplayedPositionSeconds < 5.0);

        await seekTask;
    }

    [Fact]
    public async Task LateChartTracksOrAboutCannotReplaceANewerBoard()
    {
        var tracks = await new SandboxMusicRepository().GetLibraryTracksAsync();
        var lateTracks = new TaskCompletionSource<IReadOnlyList<TrackItem>>();
        var lateAbout = new TaskCompletionSource<ListAboutModel?>();
        var active = 1;
        var first = ChartBoard.ReadAsync(lateTracks.Task, Task.FromResult<ListAboutModel?>(null), () => active == 1);
        active = 2;
        var second = ChartBoard.ReadAsync(Task.FromResult(tracks), lateAbout.Task, () => active == 2);
        active = 3;
        var about = new ListAboutModel("C", []);
        var latest = await ChartBoard.ReadAsync(Task.FromResult(tracks), Task.FromResult<ListAboutModel?>(about), () => active == 3);
        Assert.Same(about, latest?.About);
        Assert.Same(tracks, latest?.Tracks);
        lateAbout.SetResult(new ListAboutModel("B", []));
        lateTracks.SetResult(tracks);
        Assert.Null(await first);
        Assert.Null(await second);
    }

    [Fact]
    public async Task ChartPickSearchesForMissingEntryWithoutChangingPlaybackButPlayAllSkipsIt()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        using var store = new PlaybackStore(engine, repo, new NetworkRouteManager());
        var tracks = await repo.GetLibraryTracksAsync();
        var missing = tracks[0] with { IsMissing = true, Title = "A", ArtistName = "B" };
        TrackItem[] chart = [missing, tracks[1], tracks[2]];
        await store.PlayQueueAsync([tracks[3]]);
        string? query = null;
        await store.PlayChartEntryAsync(chart, 0, value => query = value);
        Assert.Equal("A B", query);
        Assert.Equal(tracks[3], store.CurrentTrack);
        Assert.Single(store.Queue);
        await store.PlayQueueAsync(chart);
        Assert.Equal(tracks[1], store.CurrentTrack);
        Assert.Equal(chart.Skip(1), store.Queue);
        await store.PlayChartEntryAsync(chart, 2, _ => Assert.Fail());
        Assert.Equal(tracks[2], store.CurrentTrack);
    }

    [Fact]
    public async Task UpcomingOrderCannotCrossThePlayingSong()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        using var store = new PlaybackStore(engine, repo, new NetworkRouteManager());
        var tracks = (await repo.GetLibraryTracksAsync()).Take(4).ToArray();
        await store.PrepareQueueAsync(tracks, 1);
        Assert.False(store.CanMoveUpcoming(2, 1));
        store.MoveUpcoming(2, 1);
        store.MoveUpcoming(1, 2);
        store.MoveUpcoming(0, 1);
        store.MoveUpcoming(3, 4);
        Assert.Equal(tracks, store.Queue);
        Assert.True(store.CanMoveUpcoming(2, 3));
        store.MoveUpcoming(2, 3);
        Assert.Equal(new[] { tracks[0], tracks[1], tracks[3], tracks[2] }, store.Queue);
        Assert.Equal(1, store.CurrentQueueIndex);
        store.MoveUpcoming(3, 2);
        Assert.Equal(tracks, store.Queue);
    }

    [Fact]
    public async Task MoveQueueItem_KeepsCurrentQueueIndexAligned()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        var router = new NetworkRouteManager();
        using var store = new PlaybackStore(engine, repo, router);

        var tracks = await repo.GetLibraryTracksAsync();
        await store.PlayQueueAsync(tracks, 2);
        var currentId = store.CurrentTrack!.Id;

        store.MoveQueueItem(0, 4);
        Assert.Equal(1, store.CurrentQueueIndex);
        Assert.Equal(currentId, store.Queue[store.CurrentQueueIndex].Id);
    }

    [Fact]
    public async Task ViewingSpeakersRestoresLocalLyricsVolumeAndPreparedPosition()
    {
        using var audio = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        using var api = new SandboxTrackFerryApiClient();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager(), api);
        var local = store.ActiveOutputTarget;
        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToArray();
        await store.RestoreAfterUpdateAsync(new PlaybackUpdateState(tracks, 0, "list", false,
            tracks[0].Id, false, 23, PlaybackMode.RepeatOne, 1));
        var lyrics = store.CurrentLyrics;
        Assert.NotNull(lyrics);
        store.SetVolume(0.23f);
        store.ToggleMute();
        store.BeginScrub(60);
        var speaker = new OutputTarget("spk-living", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false);
        await store.SelectOutputTargetAsync(speaker);
        Assert.NotNull(store.ActiveRemoteSnapshot);
        Assert.False(store.IsMuted);
        Assert.False(store.IsUserScrubbing);
        store.PlaybackMode = PlaybackMode.Sequential;
        var saved = store.CaptureSessionSnapshot();
        Assert.NotNull(saved);
        Assert.Equal("list", saved.PlaylistId);
        Assert.Equal(23d, saved.Position);
        Assert.Equal(PlaybackMode.RepeatOne, saved.Mode);
        await store.SelectOutputTargetAsync(speaker with { Id = "unavailable" });
        Assert.Null(store.ActiveRemoteSnapshot);
        await store.SelectOutputTargetAsync(local);
        store.SyncFromClock();
        Assert.Same(lyrics, store.CurrentLyrics);
        Assert.Equal(23d, store.DisplayedPositionSeconds);
        Assert.Equal(PlaybackMode.RepeatOne, store.PlaybackMode);
        Assert.Equal("list", store.ActivePlaylistId);
        Assert.True(store.IsMuted);
        store.ToggleMute();
        Assert.Equal(0.23f, store.Volume);
        Assert.False(store.IsPlaying);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task LateSeekCannotMoveAnotherTrackOrOverrideANewerSeek(bool changeTrack)
    {
        using var audio = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        await store.PlayQueueAsync((await repo.GetLibraryTracksAsync()).Take(2).ToArray());
        await store.TogglePlayPauseAsync();
        audio.SimulatedSeekDelayMs = 250;
        var slow = store.CommitSeekAsync(TimeSpan.FromSeconds(50));
        Assert.True(store.HasPendingSeek);
        audio.SimulatedSeekDelayMs = 0;
        if (changeTrack) await store.NextAsync();
        else await store.CommitSeekAsync(TimeSpan.FromSeconds(12));
        await slow;
        store.SyncFromClock();
        Assert.False(store.HasPendingSeek);
        Assert.InRange(store.DisplayedPositionSeconds, changeTrack ? 0d : 12d, changeTrack ? 4d : 12d);
    }

    [Fact]
    public async Task StoppingClearsScrubAndPendingSeek()
    {
        using var audio = new SynthFallbackAudioEngine { SimulatedSeekDelayMs = 250 };
        var repo = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        await store.PlayQueueAsync(await repo.GetLibraryTracksAsync());
        var seek = store.CommitSeekAsync(TimeSpan.FromSeconds(37));
        store.BeginScrub(48);
        await store.StopAsync();
        await seek;
        Assert.False(store.IsUserScrubbing);
        Assert.False(store.HasPendingSeek);
        Assert.Equal(0d, store.DisplayedPositionSeconds);
        Assert.Equal(0d, audio.ReadClockSnapshot().PositionSeconds);
    }

    [Fact]
    public async Task SwitchOutputTarget_SupportsRemoteSpeakerHandoff()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        var router = new NetworkRouteManager();
        using var store = new PlaybackStore(engine, repo, router);

        var tracks = await repo.GetLibraryTracksAsync();
        await store.PlayQueueAsync(tracks, 0);

        var targets = await repo.GetOutputTargetsAsync();
        var speaker = targets.First(t => t.Kind == OutputTargetKind.XiaoAiSpeaker);
        // 仅切换查看：绝不暂停本机
        await store.SelectOutputTargetAsync(speaker);
        Assert.Equal(speaker.Id, store.ActiveOutputTarget.Id);
        Assert.True(engine.ReadClockSnapshot().IsPlaying != 0);
        Assert.Contains("未推歌", store.StatusBanner);

        // 显式接力推歌：暂停本机并推送
        var ok = await store.HandoffCurrentToTargetAsync(speaker);
        Assert.True(ok);
        Assert.True(engine.ReadClockSnapshot().IsPlaying == 0);
        Assert.Contains(speaker.Name, store.StatusBanner);
    }

    [Fact]
    public async Task SequentialMode_StopsAtQueueEnd_AndLyricOffsetAllows60Seconds()
    {
        using var engine = new SynthFallbackAudioEngine();
        var repo = new SandboxMusicRepository();
        var router = new NetworkRouteManager();
        using var store = new PlaybackStore(engine, repo, router);

        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToList();
        await store.PlayQueueAsync(tracks, 1);
        Assert.Equal(PlaybackMode.Sequential, store.PlaybackMode);

        await store.NextAsync();
        Assert.False(store.IsPlaying);

        await store.AdjustLyricOffsetAsync(12500);
        Assert.Equal(12500, store.CurrentLyrics?.OffsetMs);
        await store.AdjustLyricOffsetAsync(90000);
        Assert.Equal(60000, store.CurrentLyrics?.OffsetMs);
    }

    [Fact]
    public async Task RepeatOne_ManualNextAdvances_NaturalEndRepeats()
    {
        var route = new NetworkRouteManager();
        var repo = new SandboxMusicRepository();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, route);
        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToList();

        await store.PlayQueueAsync(tracks, 0);
        store.PlaybackMode = PlaybackMode.RepeatOne;

        // 自然播完重复当前
        await store.NextAsync(isManual: false);
        Assert.Equal(tracks[0].Id, store.CurrentTrack?.Id);

        // 用户手动点「下一首」应跳出单曲循环切到下一首
        await store.NextAsync(isManual: true);
        Assert.Equal(tracks[1].Id, store.CurrentTrack?.Id);

        // R9：RepeatOne 在队列最后一首手动点「下一首」应回绕到第一首而不是停止
        await store.NextAsync(isManual: true);
        Assert.Equal(tracks[0].Id, store.CurrentTrack?.Id);
        Assert.True(store.IsPlaying);
    }

    [Fact]
    public async Task RemoteSpeakerPerspective_SeekMovesProgress_AndRestoresLocalOnReturn()
    {
        var route = new NetworkRouteManager();
        var repo = new SandboxMusicRepository();
        using var api = new SandboxTrackFerryApiClient();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, route, api);
        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToList();
        await store.PlayQueueAsync(tracks, 0);
        var localId = store.CurrentTrack!.Id;

        var speaker = new OutputTarget("spk-living", "客厅 Sound Pro", OutputTargetKind.XiaoAiSpeaker, "L09A", true, false);
        await store.SelectOutputTargetAsync(speaker);

        // 音箱能拖进度：服务端照做后，进度停在拖到的位置
        await store.CommitSeekAsync(TimeSpan.FromSeconds(60));
        Assert.False(store.HasPendingSeek);
        Assert.True(Math.Abs(store.DisplayedPositionSeconds - 60) < 2.0);

        // 切回本机桌面视角后恢复原本机曲目
        var local = new OutputTarget("local-desktop", "本机桌面 (WASAPI)", OutputTargetKind.LocalDesktop, "WASAPI", true, true);
        await store.SelectOutputTargetAsync(local);
        Assert.Equal(localId, store.CurrentTrack?.Id);
    }

    private static readonly OutputTarget Speaker = new("speaker", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false);
    private static readonly TrackItem Song = new("11", "甲", "", "", "", "", TimeSpan.FromMinutes(3),
        "", 0, 0, 0, null, 0, 0, false, false, false, "曲库", "");

    // 由用例决定何时回包，即使调用方已取消也照样返回。
    public class PlaybackStub : DispatchProxy
    {
        public RemotePlaybackSnapshotModel? Snapshot = new(true, Song.Title, "", true, 12000, 180000, 50,
            [Song, Song], 0, [null, new RemoteQueuePick(0, 1, 11)], "r", "a");
        public TaskCompletionSource<ApiActionResult> Seek = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> Push = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<string>? Stream;
        public TaskCompletionSource<ApiActionResult>? Pause;
        public TaskCompletionSource Pausing = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<ApiActionResult>? Skip;
        public List<(string Playlist, string Track, TimeSpan Position, long Session, bool Finished)> Progress = [];
        public string? Command;
        public IReadOnlyList<TrackItem>? SentQueue;
        public int SentIndex;

        protected override object? Invoke(MethodInfo? method, object?[]? args)
        {
            switch (method!.Name)
            {
                case nameof(ITrackFerryApiClient.GetRemotePlaybackSnapshotAsync): return Task.FromResult(Snapshot);
                case nameof(ITrackFerryApiClient.GetSongTechAsync): return Task.FromResult<SongTech?>(null);
                case nameof(IMusicRepository.HandoffToRemoteAsync):
                    SentQueue = (IReadOnlyList<TrackItem>)args![2]!;
                    SentIndex = (int)args[3]!;
                    return Push.Task;
                case nameof(IMusicRepository.ReportPlaylistProgressAsync):
                    Progress.Add(((string)args![0]!, (string)args[1]!, (TimeSpan)args[2]!, (long)args[3]!, (bool)args[5]!));
                    return Task.CompletedTask;
                case nameof(IMusicRepository.GetLyricsAsync):
                    return Task.FromResult(new LyricDocument((string)args![0]!, true, false, 0, []));
                case nameof(IMusicRepository.ResolveStreamUriAsync):
                    return Stream?.Task ?? Task.FromResult("sandbox://first");
                case nameof(ITrackFerryApiClient.PauseSourceAsync):
                    Command = "pause:" + ((OutputTarget)args![0]!).Id;
                    Pausing.TrySetResult();
                    if (Pause != null) return Pause.Task;
                    break;
                case nameof(ITrackFerryApiClient.JumpSpeakerQueueAsync): Command = "jump"; break;
                case nameof(ITrackFerryApiClient.TvQueueCommandAsync):
                case nameof(ITrackFerryApiClient.SendTvCommandAsync):
                case nameof(ITrackFerryApiClient.SendSpeakerControlAsync):
                    Command = (string)args![1]!;
                    if (Command == "next" && Skip != null) return Skip.Task;
                    if (Command == "seek") return Seek.Task;
                    break;
                default:
                    if (method.ReturnType == typeof(void)) return null;
                    throw new NotSupportedException(method.Name);
            }
            return Task.FromResult(new ApiActionResult(true, ""));
        }
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task LastLocalSongFinishesThePlaylistAndRestartsAtZero(bool remoteView)
    {
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStub>();
        var calls = (PlaybackStub)repo;
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStub>();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager(), api);
        var local = store.ActiveOutputTarget;
        await store.PlayQueueAsync([Song], sourcePlaylistId: "album", startPosition: TimeSpan.FromSeconds(60));
        var session = calls.Progress.Single().Session;
        if (remoteView) await store.SelectOutputTargetAsync(Speaker);
        await audio.PauseAsync();
        await audio.SeekAsync(Song.Duration);
        await store.HandleLocalEndAsync();
        var saved = store.CaptureSessionSnapshot()!;
        Assert.Equal(0, saved.Position);
        Assert.Equal(("album", Song.Id, Song.Duration, session, true), Assert.Single(calls.Progress, p => p.Finished));
        if (remoteView)
        {
            Assert.True(store.IsPlaying);
            Assert.Equal(12, store.PositionSeconds);
            await store.SelectOutputTargetAsync(local);
        }
        Assert.False(store.IsPlaying);
        Assert.Equal(0, store.PositionSeconds);
        await store.TogglePlayPauseAsync();
        Assert.True(store.IsPlaying);
        Assert.InRange(audio.ReadClockSnapshot().PositionSeconds, 0, 1);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task HandoffUsesFullSourceEvenWhenOnlyUpcomingPageIsVisible(bool confirmed)
    {
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStub>();
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStub>();
        var remote = (PlaybackStub)api;
        var target = (PlaybackStub)repo;
        var tracks = Enumerable.Range(1, 825).Select(i => Song with { Id = i.ToString(), Title = $"曲目{i}" }).ToArray();
        tracks[811] = tracks[10];
        remote.Snapshot = new(true, tracks[811].Title, "", true, 15000, 180000, 50,
            tracks.Skip(811).ToArray(), 0, RunId: 77, Total: tracks.Length, HandoffQueue: tracks, HandoffIndex: 811);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager(), api);
        await store.SelectOutputTargetAsync(Speaker);
        var action = store.HandoffCurrentToTargetAsync(Speaker with { Id = "other" });
        Assert.Null(remote.Command);
        target.Push.SetResult(confirmed);
        Assert.Equal(confirmed, await action);
        Assert.Equal(tracks, target.SentQueue);
        Assert.Equal(811, target.SentIndex);
        Assert.Equal(confirmed ? "pause:speaker" : null, remote.Command);
        Assert.Equal(confirmed ? "other" : Speaker.Id, store.ActiveOutputTarget.Id);
    }

    [Theory]
    [InlineData("next", false, true)]
    [InlineData("previous", true, false)]
    [InlineData("jump", false, false)]
    [InlineData("jump", true, true)]
    public async Task RemoteSwitchDropsSeekBeforeNewSnapshot(string command, bool tv, bool success)
    {
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStub>();
        var calls = (PlaybackStub)api;
        using var audio = new SynthFallbackAudioEngine();
        var now = DateTimeOffset.UnixEpoch;
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager(), api, () => now);
        await store.SelectOutputTargetAsync(tv ? Speaker with { Kind = OutputTargetKind.AndroidTv } : Speaker);
        calls.Snapshot = null;
        var seek = store.CommitSeekAsync(TimeSpan.FromSeconds(100));
        Assert.True(store.HasPendingSeek);
        await (command switch
        {
            "next" => store.NextAsync(),
            "previous" => store.PreviousAsync(),
            _ => store.PlayQueueIndexAsync(1)
        });
        Assert.Equal(command, calls.Command);
        Assert.False(store.HasPendingSeek);
        now = now.AddSeconds(2);
        store.SyncFromClock();
        calls.Seek.SetResult(new(success, ""));
        await seek;
        Assert.Equal(14, store.DisplayedPositionSeconds);
        now = now.AddSeconds(1);
        store.SyncFromClock();
        Assert.Equal(15, store.PositionSeconds);
    }

    [Theory]
    [InlineData(true, true, true)]
    [InlineData(true, true, false)]
    [InlineData(false, true, true)]
    [InlineData(true, false, true)]
    public async Task OnlySuccessfulPushToViewedDeviceReplacesSeek(bool same, bool pushed, bool sought)
    {
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStub>();
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStub>();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager(), api, () => DateTimeOffset.UnixEpoch);
        await store.SelectOutputTargetAsync(Speaker);
        var seek = store.CommitSeekAsync(TimeSpan.FromSeconds(100));
        var push = store.PushQueueToTargetAsync(same ? Speaker : Speaker with { Id = "other" },
            [Song with { Id = "22", Title = "乙" }], startPosition: TimeSpan.FromSeconds(31));
        Assert.True(store.HasPendingSeek);
        ((PlaybackStub)repo).Push.SetResult(pushed);
        Assert.Equal(pushed, await push);
        Assert.Equal(!(same && pushed), store.HasPendingSeek);
        ((PlaybackStub)api).Seek.SetResult(new(sought, ""));
        await seek;
        Assert.Equal(same && pushed ? 31 : 100, store.DisplayedPositionSeconds);
        store.SyncFromClock();
        Assert.Equal(same && pushed ? 31 : 100, store.PositionSeconds);
    }

    [Theory]
    [InlineData("track")]
    [InlineData("entry")]
    [InlineData("run")]
    [InlineData("index")]
    [InlineData("refresh")]
    public async Task RemoteSnapshotOnlyInvalidatesSeekForAnotherItem(string change)
    {
        using var api = DispatchProxy.Create<ITrackFerryApiClient, PlaybackStub>();
        var calls = (PlaybackStub)api;
        var initial = calls.Snapshot! with { Entry = change == "index" ? null : "a", RunId = change == "run" ? 4 : 0 };
        calls.Snapshot = initial;
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager(), api);
        await store.SelectOutputTargetAsync(Speaker);
        var first = store.CommitSeekAsync(TimeSpan.FromSeconds(80));
        var late = calls.Seek;
        calls.Seek = new(TaskCreationOptions.RunContinuationsAsynchronously);
        var latest = store.CommitSeekAsync(TimeSpan.FromSeconds(100));
        late.SetResult(new(false, ""));
        await first;
        Assert.True(store.HasPendingSeek);
        calls.Snapshot = (change switch
        {
            "track" => initial with { Queue = [Song with { Id = "22" }] },
            "entry" => initial with { Entry = "b" },
            "run" => initial with { RunId = 5 },
            "index" => initial with { CurrentIndex = 1 },
            _ => initial with { Volume = 70, Revision = "r2" }
        }) with { PositionMs = 3000 };
        await store.RefreshActiveRemoteSnapshotAsync();
        Assert.Equal(change == "refresh", store.HasPendingSeek);
        calls.Seek.SetResult(new(true, ""));
        await latest;
        Assert.Equal(change == "refresh" ? 100 : 3, store.DisplayedPositionSeconds);
    }

    [Fact]
    public async Task CancelledOutputChangeKeepsCurrentDeviceAndMode()
    {
        using var engine = new NativeAudioEngine(new SynthFallbackAudioEngine());
        var before = (engine.SelectedDeviceId, engine.OutputMode, engine.AutoSampleRateSwitch);
        using var cancel = new CancellationTokenSource();
        cancel.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
            engine.ConfigureOutputAsync("other", WasapiOutputMode.ExclusiveBitPerfect, false, cancel.Token));
        Assert.Equal(before, (engine.SelectedDeviceId, engine.OutputMode, engine.AutoSampleRateSwitch));
    }

    [Fact]
    public async Task NativeAudioEngine_RoutesFallbackAndConfigureOutputDoesNotDeadlock()
    {
        using var fallback = new SynthFallbackAudioEngine();
        using var native = new NativeAudioEngine(fallback);
        var repo = new SandboxMusicRepository();
        var track = (await repo.GetLibraryTracksAsync())[0];

        await native.LoadTrackAsync(track, "sandbox://demo-track-1", false);
        await native.PlayAsync();
        var snap = native.ReadClockSnapshot();
        Assert.Equal((byte)1, snap.IsPlaying);

        Assert.True(NativeAudioEngine.IsSandboxUri("sandbox://demo-track-1"));
        Assert.True(NativeAudioEngine.IsSandboxUri("sandbox-cache://tf-trk-01?quality=Original"));
        Assert.True(NativeAudioEngine.IsSandboxUri("sandbox-stream://tf-trk-03?quality=Original"));
        Assert.False(NativeAudioEngine.IsSandboxUri("http://127.0.0.1:18561/api/client/v1/stream/1"));

        var ok = await native.ConfigureOutputAsync("default", WasapiOutputMode.Shared, true);
        Assert.True(ok);
        await native.PauseAsync();
        Assert.Equal((byte)0, native.ReadClockSnapshot().IsPlaying);
    }

    // 引擎放完时把总长改成实际位置，再短的片段也要切一次歌，且只切一次。
    [Theory]
    [InlineData(200, 200, 1)]
    [InlineData(1, 1, 1)]
    [InlineData(0.49, 0.49, 1)]
    [InlineData(0.01, 0.01, 1)]
    [InlineData(199.5, 200, 1)]
    [InlineData(150, 200, 0)] // 中途出错停下
    [InlineData(0, 200, 0)]
    [InlineData(0, 0.4, 0)] // 还没放出声
    [InlineData(0, 0, 0)] // 没放出来
    public void NativeAudioEngine_TrackEndIsReportedOnce(double position, double duration, int times)
    {
        using var engine = new NativeAudioEngine(new SynthFallbackAudioEngine());
        var stopped = new TfAudioClockSnapshot { PositionSeconds = position, DurationSeconds = duration };
        Assert.False(engine.ReachedEnd(stopped)); // 没在放，不算放完
        Assert.False(engine.ReachedEnd(new TfAudioClockSnapshot { IsPlaying = 1, DurationSeconds = duration }));
        Assert.Equal(times, Enumerable.Range(0, 100).Count(_ => engine.ReachedEnd(stopped)));
    }

    [Fact]
    public void TrackItem_IsOnlineSource_RecognizesEnglishPlatformsAndNonNumericIds()
    {
        var baseTrack = new TrackItem("1001", "晴天", "a", "周杰伦", "alb", "叶惠美",
            TimeSpan.FromMinutes(4), "flac", 44100, 16, 0, null, 0, 0, false, false, false, "曲库", "qt");
        Assert.False(baseTrack.IsOnlineSource);

        foreach (var tag in new[] { "netease", "kuwo", "kugou", "qq", "migu" })
        {
            var online = baseTrack with { Id = $"{tag}:12345", SourceTag = tag };
            Assert.True(online.IsOnlineSource, $"平台 {tag} 应识别为在线曲目");
        }
    }

    [Theory]
    [InlineData("pause", false, 0)]
    [InlineData("seek", true, 75)]
    [InlineData("pause-seek", false, 75)]
    [InlineData("resume", true, 75)]
    [InlineData("mv", false, 0)]
    [InlineData("background", true, 0)]
    public async Task BackgroundAdvanceLoadsNextSongWithLatestLocalIntent(string action, bool playing, int seconds)
    {
        using var audio = new SynthFallbackAudioEngine();
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStub>();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        var local = store.ActiveOutputTarget;
        var first = Song with { Id = "10", Duration = TimeSpan.FromSeconds(40) };
        await store.PlayQueueAsync([first, Song]);
        await store.SelectOutputTargetAsync(Speaker);
        await audio.PauseAsync();
        await audio.SeekAsync(first.Duration);
        var stream = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        ((PlaybackStub)repo).Stream = stream;
        var advance = store.HandleLocalEndAsync();
        Assert.False(advance.IsCompleted);
        if (action == "mv") store.Mv.Pause();
        else if (action != "background")
        {
            await store.SelectOutputTargetAsync(local);
            Assert.Equal(Song, store.CurrentTrack);
            Assert.Equal(0, store.PositionSeconds);
            if (action != "seek") await store.TogglePlayPauseAsync();
            if (seconds > 0)
            {
                await store.CommitSeekAsync(TimeSpan.FromSeconds(23));
                await store.CommitSeekAsync(TimeSpan.FromSeconds(seconds));
                store.SyncFromClock();
                Assert.Equal(seconds, store.DisplayedPositionSeconds);
            }
            if (action == "resume") await store.TogglePlayPauseAsync();
            Assert.Equal(40, audio.ReadClockSnapshot().PositionSeconds);
            Assert.Equal(0, audio.ReadClockSnapshot().IsPlaying);
        }
        stream.SetResult("sandbox://next");
        await advance;
        if (action is "mv" or "background") await store.SelectOutputTargetAsync(local);
        store.SyncFromClock();
        var clock = audio.ReadClockSnapshot();
        Assert.Equal(Song, store.CurrentTrack);
        Assert.Equal(Song.Duration.TotalSeconds, clock.DurationSeconds);
        Assert.Equal(playing, store.IsPlaying);
        Assert.Equal(playing, clock.IsPlaying != 0);
        Assert.InRange(clock.PositionSeconds, (double)seconds, seconds + 2d);
        Assert.InRange(store.DisplayedPositionSeconds, (double)seconds, seconds + 2d);
    }

    [Fact]
    public async Task RemotePerspective_UsesUiDispatcher_AndLocalTrackEndAdvancesBackground()
    {
        var route = new NetworkRouteManager();
        var repo = new SandboxMusicRepository();
        using var api = new SandboxTrackFerryApiClient();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, route, api);

        var dispatchCount = 0;
        store.SetUiDispatcher(action =>
        {
            dispatchCount++;
            action();
        });

        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToList();
        await store.PlayQueueAsync(tracks, 0);

        var speaker = new OutputTarget("sp-1", "客厅 Sound Pro", OutputTargetKind.XiaoAiSpeaker, "L09A", true, false);
        await store.SelectOutputTargetAsync(speaker);
        Assert.True(dispatchCount > 0);

        // S2：远端视角下触发后台本机曲终推进，切回本机后应已静默推进至第二首且未向远端发 next
        await store.HandleLocalEndAsync();

        var local = new OutputTarget("local-desktop", "本机桌面 (WASAPI)", OutputTargetKind.LocalDesktop, "WASAPI", true, true);
        await store.SelectOutputTargetAsync(local);
        Assert.Equal(tracks[1].Id, store.CurrentTrack?.Id);
    }

    [Fact]
    public async Task PlayQueue_DispatchesUpdatesToUi_LoadsLyrics_AndResumesAfterStop()
    {
        var route = new NetworkRouteManager();
        var repo = new SandboxMusicRepository();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repo, route);

        var inUiDispatch = false;
        store.SetUiDispatcher(action =>
        {
            inUiDispatch = true;
            try { action(); }
            finally { inUiDispatch = false; }
        });

        var offThreadEvent = false;
        store.PropertyChanged += (_, _) =>
        {
            if (!inUiDispatch) offThreadEvent = true;
        };

        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToList();
        await store.PlayQueueAsync(tracks, 0);

        Assert.False(offThreadEvent, "PlayQueue/PlayQueueIndex 的全部 PropertyChanged 必须经由 UI 派发器触发");
        Assert.NotNull(store.CurrentLyrics);
        Assert.True(store.CurrentLyrics!.Lines.Count > 0, "切歌后必须正确加载当前曲目歌词");

        // 停止后再次点击播放应自动重载曲目并恢复播放，而不是卡在静音 00:00
        await store.StopAsync();
        Assert.False(store.IsPlaying);
        await store.TogglePlayPauseAsync();
        Assert.True(store.IsPlaying);
        Assert.Equal((byte)1, audio.ReadClockSnapshot().IsPlaying);

        // PrepareQueueAsync 应仅就绪曲目与歌词、不自动发声，且后续点播放立即起播
        await store.StopAsync();
        await store.PrepareQueueAsync(tracks, 1);
        Assert.False(store.IsPlaying);
        Assert.Equal(tracks[1].Id, store.CurrentTrack?.Id);
        Assert.Equal((byte)0, audio.ReadClockSnapshot().IsPlaying);
        await store.TogglePlayPauseAsync();
        Assert.True(store.IsPlaying);
        Assert.Equal((byte)1, audio.ReadClockSnapshot().IsPlaying);
    }
}
