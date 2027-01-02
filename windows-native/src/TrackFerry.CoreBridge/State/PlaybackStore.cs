using System.Collections.ObjectModel;
using System.Runtime.InteropServices;
using CommunityToolkit.Mvvm.ComponentModel;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Lyrics;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

/// <summary>
/// TrackFerry 单一播放状态源（严格遵循规划 §4）。
/// - 全部窗口（主窗、全屏沉浸页、迷你窗、桌面歌词、独立队列副窗、SMTC、托盘）只订阅此仓库
/// - 乐观更新 + 校正：播放/暂停/切歌立即反馈；拖动进度条只改 PreviewPosition；
///   松手提交 Seek 后锁定预览位并等待底层确认，超过 300ms 未确认则按底层真实时钟回退，彻底防弹回
/// - 进度始终由底层播放时钟快照推算，绝不靠 UI 定时器累加漂移
/// - 本机、小爱音箱、电视统一抽象为 <see cref="OutputTarget"/>
/// </summary>
public sealed partial class PlaybackStore : ObservableObject, IDisposable
{
    public const int SeekConfirmationTimeoutMs = 300;

    private readonly IAudioEngine _audioEngine;
    private readonly Func<DateTimeOffset> _utcNowProvider;
    private readonly ObservableCollection<TrackItem> _queue = [];
    private readonly ClientPlaybackQueue? _clientQueue = ClientPlaybackQueue.Open();

    private IMusicRepository _repository;
    private NetworkRouteManager _routeManager;
    private ITrackFerryApiClient? _apiClient;

    private bool _isUserScrubbing;
    private double _scrubPreviewSeconds;
    private bool _hasPendingSeek;
    private double _pendingSeekTargetSeconds;
    private ulong _expectedSeekGeneration;
    private DateTimeOffset _pendingSeekStartedUtc;
    private Action<Action>? _uiDispatcher;
    private float _volumeBeforeMute = 0.85f;
    private bool _disposed;

    // 切换查看远端设备时保存本机视角状态，切回本机时无损恢复
    private TrackItem? _savedLocalTrack;
    private List<TrackItem>? _savedLocalQueue;
    private int _savedLocalQueueIndex = -1;
    private bool _savedLocalPlaying;
    private double _savedLocalDuration;
    private DateTimeOffset _remoteSnapshotSyncedUtc;
    private DateTimeOffset _remoteRefreshAskedUtc;
    // 刚让远端换歌（推歌、点队列里某首）：等它真换过来之前，读到的旧状态不往界面上放，免得先闪一下别的歌
    private string? _remoteExpectTitle;
    // 让远端切了上一首/下一首：歌名还是这首就说明还没换过来
    private string? _remoteLeavingTitle;
    // 与 _queue 一一对应的音箱队列格子（远端音箱时才有）：点列表里某首就让音箱跳过去，不重推整张列表
    private IReadOnlyList<RemoteQueuePick?>? _remotePicks;
    private DateTimeOffset _remoteExpectUntilUtc;
    private string? _lastRemoteError;
    private string? _remoteUnseekableTrackId;
    private const string UnseekableHint = "这首歌在音箱上不能拖进度：服务端拿到的音频格式不支持从中间开始放（MP3、FLAC、WAV 才能拖）";
    private double _remoteSnapshotBaseSeconds;
    // 每次切换视角都有自己的轮询。上一台的慢请求不能挡住新设备，也不能写回。
    private sealed class OutputView
    {
        public int RefreshBusy;
        public int RefreshPending;
    }
    private volatile OutputView _view = new();
    private LyricDocument? _savedLocalLyrics;
    private float _savedVolumeBeforeMute;
    private long _savedPlaylistSessionMs;
    private CancellationTokenSource? _seekOperation;
    private long _playRequestGeneration; // 只标识本机播放，远端操作跟随当前视角的 _queueRequest。
    // A reload gets a new request generation but keeps the same listening event.
    private sealed record LocalHistory(long Generation, bool Recorded = false)
    {
        public DateTimeOffset NextReport;
        public Task<bool>? OnlineReport;
    }
    private LocalHistory? _history;
    private bool _engineStopped;

    [ObservableProperty] private TrackItem? _currentTrack;
    [ObservableProperty] private bool _isPlaying;
    [ObservableProperty] private bool _isBuffering;
    /// <summary>正在换歌（本机装新歌、远端切歌或推歌还没响）：界面放过场动画。</summary>
    [ObservableProperty] private bool _isSwitchingTrack;
    [ObservableProperty] private double _positionSeconds;
    [ObservableProperty] private double _durationSeconds;
    [ObservableProperty] private double _bufferedSeconds;
    [ObservableProperty] private float _volume = 0.85f;
    [ObservableProperty] private bool _isMuted;
    [ObservableProperty] private PlaybackMode _playbackMode = PlaybackMode.Sequential;
    [ObservableProperty] private int _currentQueueIndex = -1;
    [ObservableProperty] private OutputTarget _activeOutputTarget;
    [ObservableProperty] private LyricDocument? _currentLyrics;
    [ObservableProperty] private int _activeLyricLineIndex = -1;
    [ObservableProperty] private double _activeLyricLineProgress;
    [ObservableProperty] private string _statusBanner = string.Empty;

    private volatile bool _homeAllowed = true;
    private CancellationTokenSource _remoteOperations = new();
    private PlaybackMode _savedMode;
    private float _savedVolume;
    private string? _savedPlaylistId;
    private double _savedPosition;
    private bool _savedEngineStopped;

    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, bool> _pendingFavorites = new(StringComparer.OrdinalIgnoreCase);

    public async Task ResetAccountAsync()
    {
        _pendingFavorites.Clear();
        ForgetSpeakerSleepView();
        _speakerSleepSupportedBy = null;
        CancelSleep();
        LocalCache?.Bind("");
        SourceNames.Clear(); // 换了账号或服务器：上一家的服务器名称和角标不能留着
        SetHomeControlAllowed(false);
        Interlocked.Increment(ref _queueRequest);
        Interlocked.Increment(ref _playRequestGeneration);
        Interlocked.Increment(ref _lyricsLoadGeneration);
        var stop = StopLocalAudioAsync(CancellationToken.None);
        await RunOnUiAsync(() =>
        {
            _engineStopped = true;
            ResetOutputView();
            _savedLocalTrack = null;
            _savedLocalLyrics = null;
            _savedLocalQueue = null;
            _savedPlaylistId = null;
            _savedLibraryQueue?.Dispose();
            _savedLibraryQueue = null;
            _savedLocalPlaying = false;
            _hasPendingSeek = _isUserScrubbing = false;
            CloseLibraryQueue();
            ApplyExplicitQueue([], -1);
            ActiveOutputTarget = new OutputTarget("local", "本机高解析输出 (WASAPI)", OutputTargetKind.LocalDesktop,
                "Windows 桌面端", true, true);
            ActiveRemoteSnapshot = null;
            ActivePlaylistId = null;
            CurrentTrack = null;
            CurrentLyrics = null;
            ActiveLyricLineIndex = -1;
            IsPlaying = IsBuffering = IsSwitchingTrack = false;
            PositionSeconds = BufferedSeconds = DurationSeconds = 0;
            StatusBanner = "";
            CurrentTrackChanged?.Invoke(this, null);
            PlaybackStateChanged?.Invoke(this, false);
            NotifyQueueChanged();
        });
        await stop;
    }

    public void SetHomeControlAllowed(bool allowed)
    {
        if (_homeAllowed == allowed) return;
        ForgetSpeakerSleepView();
        if (allowed)
        {
            _remoteOperations = new CancellationTokenSource();
            _homeAllowed = true;
            return;
        }
        if (!SleepOnLocal) CancelSleep();
        _homeAllowed = false;
        _remoteOperations.Cancel();
    }

    public void ForceLocalExperience()
    {
        SetHomeControlAllowed(false);
        if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop) return;
        Interlocked.Increment(ref _queueRequest);
        Interlocked.Increment(ref _playRequestGeneration);
        Interlocked.Increment(ref _lyricsLoadGeneration);
        _savedLocalQueue ??= [];
        _engineStopped = _savedEngineStopped || _savedLocalTrack is null;
        _savedLocalPlaying = !_engineStopped && _audioEngine.ReadClockSnapshot().IsPlaying != 0;
        _ = SelectOutputTargetAsync(new OutputTarget("local", "本机高解析输出 (WASAPI)",
            OutputTargetKind.LocalDesktop, "Windows 桌面端", true, true));
        StatusBanner = "";
    }

    partial void OnStatusBannerChanged(string value)
    {
        if (!string.IsNullOrEmpty(value) && value.Contains("失败"))
            TrackFerry.CoreBridge.Diagnostics.DiagLog.W("提示", value);
    }
    [ObservableProperty] private string? _activePlaylistId;
    private long _playlistSessionMs;
    private long _lastProgressMs;

    public ReadOnlyObservableCollection<TrackItem> Queue { get; }
    public IAudioEngine AudioEngine => _audioEngine;
    public IMusicRepository Repository => _repository;
    public NetworkRouteManager RouteManager => _routeManager;

    public bool IsUserScrubbing => _isUserScrubbing;
    public bool HasPendingSeek => _hasPendingSeek;
    public double DisplayedPositionSeconds =>
        _isUserScrubbing ? _scrubPreviewSeconds :
        _hasPendingSeek ? _pendingSeekTargetSeconds :
        PositionSeconds;

    public event EventHandler<TrackItem?>? CurrentTrackChanged;
    public event EventHandler<(string TrackId, bool IsFavorite)>? FavoriteChanged;
    public event Action<TrackItem>? LocalPlaybackStarted;
    public event Action<string>? OfflinePlaybackUnavailable;
    public bool ShowingOfflineHint => StatusBanner == OfflinePlaybackException.Hint;

    private void ReportPlaybackFailure(Exception error, bool local = true)
    {
        if (local && !ViewingLocal)
        {
            _savedLocalPlaying = false;
            _savedEngineStopped = true;
            return;
        }
        IsPlaying = IsSwitchingTrack = IsBuffering = false;
        _engineStopped = true;
        PlaybackStateChanged?.Invoke(this, false);
        if (error is OperationCanceledException) return;
        StatusBanner = error is OfflinePlaybackException or AudioUnavailableException ? error.Message : "播放失败，请重试";
        if (error is OfflinePlaybackException) OfflinePlaybackUnavailable?.Invoke(StatusBanner);
    }

    private (long Generation, Action<TrackItem> Record)? _searchChoice;

    private void ConfirmSearch(TrackItem song, long generation)
    {
        if (_searchChoice is not { } choice || choice.Generation != generation) return;
        _searchChoice = null;
        choice.Record(song);
    }

    public event EventHandler<bool>? PlaybackStateChanged;

    public PlaybackStore(
        IAudioEngine audioEngine,
        IMusicRepository repository,
        NetworkRouteManager routeManager,
        ITrackFerryApiClient? apiClient = null,
        Func<DateTimeOffset>? utcNowProvider = null)
    {
        _audioEngine = audioEngine;
        _pendingFavorites.Clear();
        _repository = repository;
        if (repository is CoreMusicRepository core) core.WmaEngine = audioEngine as IWmaAudioEngine;
        _routeManager = routeManager;
        _apiClient = apiClient;
        _utcNowProvider = utcNowProvider ?? (() => DateTimeOffset.UtcNow);

        Queue = new ReadOnlyObservableCollection<TrackItem>(_queue);
        _activeOutputTarget = new OutputTarget(
            "local-desktop", "本机桌面 (WASAPI)", OutputTargetKind.LocalDesktop,
            "Windows 11 高解析音频引擎", true, true);

        _audioEngine.SetVolume(_volume);
        _audioEngine.TrackEnded += OnAudioEngineTrackEnded;
        if (_apiClient is not null) _apiClient.LiveFlowReceived += OnLiveFlowReceived;
        CurrentTrackChanged += (_, track) => RefreshQuality(track);
    }

    public PlaybackStore(
        IAudioEngine audioEngine,
        IMusicRepository repository,
        NetworkRouteManager routeManager,
        Func<DateTimeOffset>? utcNowProvider)
        : this(audioEngine, repository, routeManager, null, utcNowProvider)
    {
    }

    public void SetUiDispatcher(Action<Action>? dispatcher)
    {
        _uiDispatcher = dispatcher;
    }

    private void RunOnUi(Action action)
    {
        var disp = _uiDispatcher;
        if (disp is null)
        {
            action();
            return;
        }
        disp(action);
    }

    public void SwitchRepository(IMusicRepository repository, NetworkRouteManager routeManager, ITrackFerryApiClient? apiClient = null)
    {
        DiscardPrediction();
        if (!ReferenceEquals(_repository, repository))
        {
            ForgetSpeakerSleepView();
            CancelSleep();
            Interlocked.Increment(ref _queueRequest);
            RunOnUi(() =>
            {
                if (_libraryQueue is not null) RetainCurrentQueueTrack();
                _savedLibraryQueue?.Dispose();
                _savedLibraryQueue = null;
            });
        }
        _pendingFavorites.Clear();
        _repository = repository;
        if (repository is CoreMusicRepository core) core.WmaEngine = _audioEngine as IWmaAudioEngine;
        _routeManager = routeManager;
        if (apiClient is not null && !ReferenceEquals(_apiClient, apiClient))
        {
            ForgetSpeakerSleepView();
            // 同一台服务端重连可能重建 HTTP 客户端，仍沿用已确认的接口能力。
            _speakerSleepSupportedBy = _speakerSleepSupportedBy is HttpTrackFerryApiClient { ExpectedServerId.Length: > 0 } previous &&
                apiClient is HttpTrackFerryApiClient next && previous.ExpectedServerId == next.ExpectedServerId ? apiClient : null;
            if (_sleepTarget?.Kind == OutputTargetKind.XiaoAiSpeaker) CancelSleep();
            if (_apiClient is not null) _apiClient.LiveFlowReceived -= OnLiveFlowReceived;
            _view = new();
            _apiClient = apiClient;
            _apiClient.LiveFlowReceived += OnLiveFlowReceived;
        }
    }

    private void OnLiveFlowReceived(object? sender, CommandFlowRecord rec)
    {
        if (_disposed || !ReferenceEquals(sender, _apiClient) || rec.Trial || ViewingLocal) return;
        if (!string.IsNullOrWhiteSpace(rec.DeviceId) &&
            !string.Equals(rec.DeviceId, ActiveOutputTarget.Id, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        _ = RefreshActiveRemoteSnapshotAsync(CancellationToken.None);
    }

    public Task PlayChartEntryAsync(IReadOnlyList<TrackItem> chart, int index, Action<string> search)
    {
        if (index < 0 || index >= chart.Count) return Task.CompletedTask;
        var track = chart[index];
        if (track.IsMissing) search($"{track.Title} {track.ArtistName}".Trim());
        return track.CanPlay ? PlayQueueAsync(chart, index) : Task.CompletedTask;
    }

    /// <summary>
    /// 使用指定曲目列表替换播放队列并从指定索引开始播放。
    /// </summary>
    public async Task PlayQueueAsync(
        IReadOnlyList<TrackItem> tracks,
        int startIndex = -1,
        string? sourcePlaylistId = null,
        TimeSpan? startPosition = null,
        CancellationToken ct = default,
        bool ordered = false,
        bool shuffled = false,
        Action<TrackItem>? onConfirmed = null)
    {
        if (tracks.Count == 0) return;

        var requested = QueueRules.Start(tracks.Count, Math.Max(0, startIndex));
        var copy = tracks.Where(track => track.CanPlay).ToList();
        if (copy.Count == 0)
        {
            StatusBanner = "列表中没有可播放的歌曲";
            return;
        }
        var safeIndex = tracks.Take(requested).Count(track => track.CanPlay);
        if (safeIndex == copy.Count) safeIndex = 0;
        if (!tracks[requested].CanPlay) startPosition = null;
        if (!ViewingLocal && copy.Count > ListRules.MaxQueue)
        {
            var target = ActiveOutputTarget;
            if (await PushQueueToTargetAsync(target, copy, startIndex < 0 ? -1 : safeIndex, playlistId: sourcePlaylistId,
                startPosition: startPosition, ct: ct, ordered: ordered).ConfigureAwait(false))
                RunOnUi(() => onConfirmed?.Invoke(copy[safeIndex]));
            return;
        }
        // 从原列表点下一首也会重建队列。已取完的文件留给正式加载核对。
        YieldPreload();
        var request = Interlocked.Increment(ref _queueRequest);
        var view = _view;
        await RunOnUiAsync(() =>
        {
            if (_disposed || view != _view || request != Volatile.Read(ref _queueRequest)) return;
            // 分钟定时跟随设备，只有曲终暂停才跟随当前这首。
            if (ViewingLocal && PauseAtEnd) CancelSleep();
            CloseLibraryQueue();
            ActiveRemoteSnapshot = null;
            ApplyExplicitQueue(copy, safeIndex);
            ActivePlaylistId = sourcePlaylistId;
            _playlistSessionMs = Math.Max(_lastProgressMs + 1, _utcNowProvider().ToUnixTimeMilliseconds());
            // 列表设了按顺序放一次：和网页、音箱一样换成顺序播放，放完就停；随机起播则切出单曲循环
            if (ordered) PlaybackMode = PlaybackMode.Sequential;
            else if (shuffled) PlaybackMode = PlaybackMode.Shuffle;
            // 随机模式下开一张列表：点的这首先放，其余真打乱
            if (!shuffled && PlaybackMode == PlaybackMode.Shuffle && ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop) ArrangeLocal(shuffle: true);
            NotifyQueueChanged(keepPrediction: ViewingLocal);
        }).ConfigureAwait(false);

        if (_disposed || view != _view || request != Volatile.Read(ref _queueRequest)) return;
        var start = !ViewingLocal && startIndex < 0 ? -1 : CurrentQueueIndex >= 0 ? CurrentQueueIndex : safeIndex;
        await PlayQueueIndexAsync(start, startPosition, ct, onConfirmed).ConfigureAwait(false);
        if (view == _view && request == Volatile.Read(ref _queueRequest) && copy.Count == 1 &&
            sourcePlaylistId is null && ViewingLocal && _apiClient is { } api)
            _ = FollowSingleAsync(api, copy[0].Id, request);
    }

    /// <summary>
    /// 同网页、手机、电视：单曲在本机开播后，一次跟上 ListRules.Follow 首服务端抽的随机歌，只跟这一次；之后按播放模式往下放。
    /// </summary>
    private async Task FollowSingleAsync(ITrackFerryApiClient api, string firstId, long request)
    {
        IReadOnlyList<TrackItem> more;
        try { more = await api.GetFollowTracksAsync().ConfigureAwait(false); }
        catch { return; }
        if (more.Count == 0) return;
        await RunOnUiAsync(() =>
        {
            if (Volatile.Read(ref _queueRequest) != request || _libraryQueue is not null || _queue.Count != 1 || _queue[0].Id != firstId) return;
            var seen = new HashSet<string> { firstId };
            foreach (var track in more.Take(ListRules.Follow))
            {
                if (!track.CanPlay || !seen.Add(track.Id)) continue;
                var synced = SyncFavorite(track);
                _queue.Insert(_clientQueue?.Insert(synced, next: false) ?? _queue.Count, synced);
            }
            NotifyQueueChanged();
        }).ConfigureAwait(false);
    }

    /// <summary>
    /// 仅预载队列、首曲元数据与歌词，保持暂停就绪（不自动发声，用户点击播放或按空格时再起播）。
    /// </summary>
    public async Task PrepareQueueAsync(
        IReadOnlyList<TrackItem> tracks,
        int startIndex = 0,
        string? sourcePlaylistId = null,
        CancellationToken ct = default)
    {
        if (tracks.Count == 0) return;

        var copy = tracks.Where(track => track.CanPlay).ToList();
        if (copy.Count == 0) return;
        var requested = QueueRules.Start(tracks.Count, startIndex);
        var safeIndex = tracks.Take(requested).Count(track => track.CanPlay);
        if (safeIndex == copy.Count) safeIndex = 0;
        var track = SyncFavorite(copy[safeIndex]);
        DiscardPrediction();
        var myGen = Interlocked.Increment(ref _playRequestGeneration);
        var lyricsGen = Interlocked.Increment(ref _lyricsLoadGeneration);
        Interlocked.Increment(ref _queueRequest);

        await RunOnUiAsync(() =>
        {
            if (myGen != Volatile.Read(ref _playRequestGeneration) || lyricsGen != Volatile.Read(ref _lyricsLoadGeneration)) return;
            CancelSeek();
            IsSwitchingTrack = false;
            if (ViewingLocal && PauseAtEnd) CancelSleep();
            CloseLibraryQueue();
            ApplyExplicitQueue(copy, safeIndex);
            ActivePlaylistId = sourcePlaylistId;
            _playlistSessionMs = Math.Max(_lastProgressMs + 1, _utcNowProvider().ToUnixTimeMilliseconds());
            track = SyncFavorite(track);
            CurrentTrack = track;
            DurationSeconds = Math.Max(1.0, track.Duration.TotalSeconds);
            PositionSeconds = 0.0;
            BufferedSeconds = 0.0;
            IsBuffering = false;
            IsPlaying = false;
            _engineStopped = true;
            _hasPendingSeek = false;
            CurrentLyrics = null;
            ActiveLyricLineIndex = -1;
            ActiveLyricLineProgress = 0;

            CurrentTrackChanged?.Invoke(this, track);
            PlaybackStateChanged?.Invoke(this, false);
            NotifyQueueChanged();
        }).ConfigureAwait(false);

        LyricDocument? lyrics = null;
        try
        {
            lyrics = await _repository.GetLyricsAsync(track.Id, ct).ConfigureAwait(false);
        }
        catch { }

        if (myGen != Volatile.Read(ref _playRequestGeneration)) return;

        RunOnUi(() =>
        {
            if (myGen != Volatile.Read(ref _playRequestGeneration) || lyricsGen != Volatile.Read(ref _lyricsLoadGeneration)) return;
            CurrentLyrics = LocalLyrics(track, lyrics);
            UpdateLyricTracking(TimeSpan.Zero);
        });
    }

    /// <summary>
    /// 将曲目插入当前播放项的下一位。
    /// </summary>
    public async Task<ApiActionResult> InsertAsync(TrackItem track, bool next, CancellationToken ct = default)
    {
        var target = ActiveOutputTarget;
        if (!track.CanPlay) return new(false, "这首歌暂不可播");
        if (target.Kind == OutputTargetKind.LocalDesktop)
        {
            if (next) EnqueueNext(track);
            else EnqueueEnd(track);
            return new(true, next ? "已加入下一首" : "已放到队尾");
        }
        if (_apiClient is null) return new(false, "无法连接到播放设备");
        var result = await _apiClient.InsertRemoteAsync(target, track, next, ct).ConfigureAwait(false);
        if (result.Ok && target.Id == ActiveOutputTarget.Id) RefreshRemoteSoon(250);
        return result;
    }

    public async Task<ApiActionResult> RemoveAsync(int index, CancellationToken ct = default)
    {
        if (index < 0 || index >= _queue.Count) return new(false, "队列已更新");
        var target = ActiveOutputTarget;
        if (target.Kind == OutputTargetKind.LocalDesktop)
        {
            if (!TryRemoveQueueItem(index)) return new(false, "队列已变化，请重新选择");
            return new(true, "已移除");
        }
        if (_apiClient is null) return new(false, "无法连接到播放设备");
        ApiActionResult result;
        if (IsTvOrCast(target.Kind))
        {
            if (ActiveRemoteSnapshot is not { Revision.Length: > 0 } snapshot || index >= snapshot.Queue.Count)
                return new(false, "未取得电视队列，请刷新");
            result = await _apiClient.TvQueueCommandAsync(target.Id, "remove", index, snapshot.Revision, snapshot.Entry, ct);
        }
        else
        {
            if (_remotePicks is not { } picks || index >= picks.Count || picks[index] == null && index != CurrentQueueIndex)
                return new(false, "未取得音箱队列，请刷新");
            result = await _apiClient.RemoveSpeakerItemAsync(target.Id, picks[index], ct);
        }
        if (target.Id == ActiveOutputTarget.Id) await RefreshActiveRemoteSnapshotAsync(ct);
        return result;
    }

    public void EnqueueNext(TrackItem track)
    {
        YieldPreload();
        if (!track.CanPlay) return;
        track = SyncFavorite(track);
        if (_libraryQueue is not null)
        {
            var index = QueueRules.InsertAfter(_libraryCount, _libraryIndex);
            EditLibraryQueue(queue => queue.Insert(index, track), _libraryIndex);
            return;
        }
        var insertAt = _clientQueue?.Insert(track, next: true) ?? QueueRules.InsertAfter(_queue.Count, CurrentQueueIndex);
        _queue.Insert(insertAt, track);
        NotifyQueueChanged();
    }

    /// <summary>
    /// 追加到队列末尾。
    /// </summary>
    public void EnqueueEnd(TrackItem track)
    {
        YieldPreload();
        if (!track.CanPlay) return;
        track = SyncFavorite(track);
        if (_libraryQueue is not null)
        {
            EditLibraryQueue(queue => queue.Insert(_libraryCount, track), _libraryIndex);
            return;
        }
        _queue.Insert(_clientQueue?.Insert(track, next: false) ?? _queue.Count, track);
        NotifyQueueChanged();
    }

    // “接下来”只能在当前曲目之后排序。浏览整库的其他页时，当前曲目可能在可见页以外。
    public bool CanMoveUpcoming(int from, int to)
    {
        var current = _libraryQueue is null ? CurrentQueueIndex : _libraryIndex;
        return ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop && current >= 0 &&
            from >= 0 && from < _queue.Count && to >= 0 && to < _queue.Count && from != to &&
            QueuePageOffset + Math.Min(from, to) > current;
    }

    public void MoveUpcoming(int from, int to)
    {
        if (CanMoveUpcoming(from, to)) MoveQueueItem(from, to);
    }

    /// <summary>
    /// 拖拽重排队列曲目，并保持 CurrentQueueIndex 精准指向当前曲目。
    /// </summary>
    public void MoveQueueItem(int oldIndex, int newIndex)
    {
        if (!KeepQueuePosition()) return;
        if (oldIndex < 0 || oldIndex >= _queue.Count || newIndex < 0 || newIndex >= _queue.Count || oldIndex == newIndex)
        {
            return;
        }

        if (_libraryQueue is not null)
        {
            var from = _libraryOffset + oldIndex;
            var to = _libraryOffset + newIndex;
            EditLibraryQueue(queue => queue.Move(from, to), QueueRules.Move(_libraryIndex, from, to));
            return;
        }
        var change = _clientQueue?.Move(oldIndex, newIndex);
        _queue.Move(oldIndex, change?.Position ?? newIndex);
        CurrentQueueIndex = change?.Current ?? QueueRules.Move(CurrentQueueIndex, oldIndex, newIndex);
        NotifyQueueChanged();
    }

    // 旧页的下标不能用于新页，刚才的「下一首」也可能已成为正在播放的歌。
    private bool KeepQueuePosition()
    {
        var revision = QueueRevision;
        YieldPreload();
        return revision == QueueRevision;
    }

    public void RemoveQueueItem(int index) => TryRemoveQueueItem(index);

    private bool TryRemoveQueueItem(int index)
    {
        if (!KeepQueuePosition() || index < 0 || index >= _queue.Count) return false;
        if (_libraryQueue is not null)
        {
            var absolute = _libraryOffset + index;
            EditLibraryQueue(queue => queue.Remove(absolute), QueueRules.Remove(_libraryCount, _libraryIndex, absolute));
            return true;
        }
        CurrentQueueIndex = _clientQueue?.Remove(index).Current ?? QueueRules.Remove(_queue.Count, CurrentQueueIndex, index);
        _queue.RemoveAt(index);
        NotifyQueueChanged();
        return true;
    }

    public async Task PlayQueueIndexAsync(int index, TimeSpan? startPosition = null, CancellationToken ct = default,
        Action<TrackItem>? onConfirmed = null)
    {
        if (!KeepQueuePosition()) return;
        if (_libraryQueue is not null)
        {
            if (index >= 0 && index < _queue.Count)
                await PlayLibraryIndexAsync(_libraryOffset + index, startPosition, ct).ConfigureAwait(false);
            return;
        }

        // 音箱自己的队列：让它跳到那一格（随机、点歌、续播都还在），不把剩下的歌重推一遍
        var target = ActiveOutputTarget;
        if (IsTvOrCast(target.Kind) && _apiClient != null && ActiveRemoteSnapshot is { Revision.Length: > 0 } snapshot &&
            index >= 0 && index < snapshot.Queue.Count && index < _queue.Count && snapshot.Queue[index].Id == _queue[index].Id)
        {
            BeginRemoteCommand();
            CancelSeek();
            var result = await _apiClient.TvQueueCommandAsync(target.Id, "jump", index, snapshot.Revision, snapshot.Entry, ct);
            if (!result.Ok) RunOnUi(() => StatusBanner = result.Message);
            RefreshRemoteSoon(250);
            return;
        }
        if (target.Kind != OutputTargetKind.LocalDesktop && !IsTvOrCast(target.Kind) && _apiClient is not null &&
            _remotePicks is { } picks && index >= 0 && index < picks.Count && index < _queue.Count && picks[index] is { } pick)
        {
            BeginRemoteCommand();
            CancelSeek();
            ExpectRemoteTitle(_queue[index].Title);
            ApiActionResult jumped;
            try { jumped = await _apiClient.JumpSpeakerQueueAsync(target.Id, pick, ct).ConfigureAwait(false); }
            catch (Exception ex) when (ex is not OperationCanceledException) { jumped = new ApiActionResult(false, ex.Message); }
            if (!jumped.Ok)
            {
                EndRemoteSwitch();
                TrackFerry.CoreBridge.Diagnostics.DiagLog.W("控制", $"跳到队列里的歌 → {target.Name} 没照做：{jumped.Message}");
                RunOnUi(() => StatusBanner = $"「{target.Name}」没照做：{jumped.Message}");
            }
            RefreshRemoteSoon(800);
            return;
        }

        if (!ViewingLocal && ActiveRemoteSnapshot != null)
        {
            RunOnUi(() => StatusBanner = "设备没有提供跳转位置，已保留原队列");
            return;
        }
        await PlayExplicitIndexAsync(index, startPosition, ct, onConfirmed, null).ConfigureAwait(false);
    }

    private Task PlayExplicitIndexAsync(int index, TimeSpan? startPosition, CancellationToken ct,
        Action<TrackItem>? onConfirmed, long? endedGeneration, bool resume = false)
    {
        var request = Volatile.Read(ref _queueRequest);
        var view = _view;
        return PlaySelectionAsync(() =>
        {
            if (!QueueRequestCurrent(view, request, endedGeneration)) return null;
            if (endedGeneration != null && !ViewingLocal)
            {
                if (_savedLocalQueue == null || index < 0 || index >= _savedLocalQueue.Count) return null;
                _savedLocalQueueIndex = index;
                return _savedLocalQueue[index];
            }
            var at = index == -1 && !ViewingLocal ? 0 : index;
            var selected = _clientQueue?.Select(at) ?? QueueRules.Select(_queue.Count, at);
            if (selected < 0) return null;
            CurrentQueueIndex = selected;
            NotifyQueueChanged(keepPrediction: true);
            return _queue[selected];
        }, index, startPosition, ct, onConfirmed, endedGeneration, resume);
    }

    private Task PlayResolvedTrackAsync(TrackItem track, TimeSpan? position, CancellationToken ct) =>
        PlaySelectionAsync(() => track, null, position, ct);

    private bool CanPublish(OutputView view, long? endedGeneration) => !_disposed &&
        (endedGeneration is { } ended ? LocalPlaying && ended == Volatile.Read(ref _playRequestGeneration) : view == _view);

    // 后台曲终归本机，查看的设备换了或收到指令，都不影响正在选的下一首。
    private bool QueueRequestCurrent(OutputView view, long request, long? endedGeneration) =>
        request == Volatile.Read(ref _queueRequest) || endedGeneration != null && (!ViewingLocal || view != _view);

    // 选位置和发布歌曲只经过一次 UI 调度。曲终读页或排队期间的暂停优先于自动推进。
    private async Task PlaySelectionAsync(Func<TrackItem?> select, int? queueIndex,
        TimeSpan? startPosition, CancellationToken ct, Action<TrackItem>? onConfirmed = null, long? endedGeneration = null, bool resume = false)
    {
        var view = _view;
        var target = ActiveOutputTarget;
        var local = endedGeneration != null || target.Kind == OutputTargetKind.LocalDesktop;
        LocalLoad? load = null;
        Task? silence = null;
        TrackItem? track = null;
        IReadOnlyList<TrackItem>? queueSnapshot = null;
        long myGen = 0;
        int lyricsGen = 0;
        bool Current() => local ? myGen == Volatile.Read(ref _playRequestGeneration)
            : view == _view && myGen == Volatile.Read(ref _queueRequest);
        await RunOnUiAsync(() =>
        {
            if (!CanPublish(view, endedGeneration)) return;
            view = _view;
            track = select();
            if (track == null) return;
            track = SyncFavorite(track);
            if (local)
            {
                myGen = Interlocked.Increment(ref _playRequestGeneration);
                resume &= CurrentTrack?.Id == track.Id;
                if (resume)
                    Interlocked.CompareExchange(ref _compatibleGeneration, myGen, myGen - 1);
                _searchChoice = onConfirmed == null ? null : (myGen, onConfirmed);
                // Manual replacements relinquish output immediately. Keep the cache
                // lease until the new selection is installed, including a repeated song.
                if (endedGeneration == null && LocalPlaying) silence = _audioEngine.StopAsync(ct);
                load = _localLoad = new LocalLoad(myGen) { Seek = startPosition is { TotalSeconds: > 0.1 } ? startPosition : null };
                var heard = resume && Volatile.Read(ref _history) is { Recorded: true } prior && prior.Generation == myGen - 1;
                Volatile.Write(ref _history, new LocalHistory(myGen, heard));
                if (!ViewingLocal)
                {
                    _savedLocalTrack = track;
                    _savedLocalLyrics = null;
                    _savedPosition = 0;
                    _savedLocalDuration = track.Duration.TotalSeconds;
                    return;
                }
            }
            else
            {
                myGen = Interlocked.Increment(ref _queueRequest);
                if (queueIndex != null) queueSnapshot = _queue.ToList();
            }
            lyricsGen = Interlocked.Increment(ref _lyricsLoadGeneration);
            if (ViewingLocal && PauseAtEnd && !resume) CancelSleep();
            _mvHolds = false;
            CancelSeek();
            if (ShowingOfflineHint) StatusBanner = "";
            // 乐观更新界面状态（全部在 UI 线程安全执行）
            track = SyncFavorite(track);
            CurrentTrack = track;
            DurationSeconds = Math.Max(1.0, track.Duration.TotalSeconds);
            PositionSeconds = startPosition?.TotalSeconds ?? 0.0;
            BufferedSeconds = 0.0;
            IsBuffering = true;
            IsSwitchingTrack = true;
            IsPlaying = true;
            _engineStopped = false;
            _hasPendingSeek = false;
            CurrentLyrics = null;
            ActiveLyricLineIndex = -1;
            ActiveLyricLineProgress = 0;

            CurrentTrackChanged?.Invoke(this, track);
            PlaybackStateChanged?.Invoke(this, true);
        }).ConfigureAwait(false);
        if (track == null || !Current()) return;

        // 并发拉取流地址与逐字歌词
        var quality = _routeManager.ResolveEffectiveQuality();
        async Task<LyricDocument> ReadLyricsAsync()
        {
            try { return await _repository.GetLyricsAsync(track.Id, ct).ConfigureAwait(false); }
            catch (Exception ex)
            {
                if (!ct.IsCancellationRequested)
                    Diagnostics.DiagLog.W("歌词", $"「{track.Title}」歌词加载失败", ex);
                return new LyricDocument(track.Id, true, false, 0, Array.Empty<LyricLine>());
            }
        }
        var lyricsTask = local && !ViewingLocal ? null : ReadLyricsAsync();

        try
        {
            if (load != null)
            {
                await OpenLocalSelectionAsync(track, quality, load, silence, ct).ConfigureAwait(false);
            }
            else
            {
                ExpectRemoteTitle(track.Title);
                string? note = null;
                var pushed = await _repository.HandoffToRemoteAsync(
                    target.Kind,
                    target.Id,
                    queueSnapshot ?? new[] { track },
                    queueIndex ?? 0,
                    startPosition ?? TimeSpan.Zero,
                    MapModeToApi(PlaybackMode),
                    null,
                    ActivePlaylistId,
                    ct, message => note = message).ConfigureAwait(false);
                if (!Current()) return;
                if (pushed) RunOnUi(() => { if (Current()) onConfirmed?.Invoke(track); });
                AfterRemotePush(target, pushed, track.Title, startPosition?.TotalSeconds ?? 0);
                if (note != null) RunOnUi(() => { if (Current()) StatusBanner = note; });
            }
        }
        catch (Exception ex)
        {
            bool Relevant() => Current() && (view == _view || local && ex is OfflinePlaybackException or AudioUnavailableException);
            if (!Relevant()) return;
            if (ex is not OperationCanceledException) Diagnostics.DiagLog.E("播放", $"「{track.Title}」加载失败", ex);
            await RunOnUiAsync(() =>
            {
                if (!Relevant()) return;
                if (view == _view) EndRemoteSwitch();
                ReportPlaybackFailure(ex, local: local);
            }).ConfigureAwait(false);
            if (ex is OperationCanceledException && ct.IsCancellationRequested) throw;
            return;
        }

        if (lyricsTask == null) return;
        var lyrics = await lyricsTask.ConfigureAwait(false);
        if (!Current()) return;

        RunOnUi(() =>
        {
            if (!Current() || view != _view || CurrentTrack?.Id != track.Id) return;
            IsBuffering = false;
            if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop || _remoteExpectTitle is null) IsSwitchingTrack = false;
            if (lyricsGen == Volatile.Read(ref _lyricsLoadGeneration)) CurrentLyrics = LocalLyrics(track, lyrics);
            UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
        });

        _ = ReportProgressAsync(force: true);
    }

    private async Task ReportProgressAsync(bool force = false, bool finished = false)
    {
        var visible = ViewingLocal;
        if (_disposed || !visible && !finished) return;
        var playlist = visible ? ActivePlaylistId : _savedPlaylistId;
        var track = visible ? CurrentTrack : _savedLocalTrack;
        var session = visible ? _playlistSessionMs : _savedPlaylistSessionMs;
        if (string.IsNullOrWhiteSpace(playlist) || track is null || session <= 0) return;
        var now = _utcNowProvider().ToUnixTimeMilliseconds();
        if (!force && (!IsPlaying || now - _lastProgressMs < 10000)) return;
        var sampled = Math.Max(Math.Max(_lastProgressMs + 1, session), now);
        _lastProgressMs = sampled;
        try
        {
            var position = finished ? _audioEngine.ReadClockSnapshot().PositionSeconds : PositionSeconds;
            await _repository.ReportPlaylistProgressAsync(playlist, track.Id,
                TimeSpan.FromSeconds(Math.Max(0, position)), session, sampled, finished).ConfigureAwait(false);
        }
        catch (Exception error)
        {
            TrackFerry.CoreBridge.Diagnostics.DiagLog.W("进度", "歌单进度上报失败", error);
        }
    }

    /// <summary>
    /// 乐观切换播放/暂停，底层异常时自动回滚校正。
    /// </summary>
    private static bool IsTvOrCast(OutputTargetKind kind) =>
        kind is OutputTargetKind.AndroidTv or OutputTargetKind.DlnaRenderer;

    public RemotePlaybackSnapshotModel? ActiveRemoteSnapshot { get; private set; }

    public async Task StopAsync(CancellationToken ct = default)
    {
        DiscardPrediction();
        _ = ReportProgressAsync(force: true);
        Interlocked.Increment(ref _queueRequest);
        if (ViewingLocal) Interlocked.Increment(ref _playRequestGeneration);
        if (ViewingLocal && SleepOnLocal) CancelSleep();
        _engineStopped = true;
        CancelSeek();
        RunOnUi(() =>
        {
            EndRemoteSwitch();
            IsBuffering = false;
            IsPlaying = false;
            PositionSeconds = 0;
            OnPropertyChanged(nameof(DisplayedPositionSeconds));
            PlaybackStateChanged?.Invoke(this, false);
        });
        try
        {
            if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop)
            {
                await StopLocalAudioAsync(ct).ConfigureAwait(false);
            }
            else if (_apiClient is not null)
            {
                if (IsTvOrCast(ActiveOutputTarget.Kind))
                    await _apiClient.SendTvCommandAsync(ActiveOutputTarget.Id, "stop", null, null, ct).ConfigureAwait(false);
                else
                    await _apiClient.SendSpeakerControlAsync(ActiveOutputTarget.Id, "stop", null, ct).ConfigureAwait(false);
            }
        }
        catch { }
    }

    public async Task TogglePlayPauseAsync(CancellationToken ct = default)
    {
        if (CurrentTrack is null)
        {
            if (_libraryQueue is not null && _libraryCount > 0)
                await PlayLibraryIndexAsync(0, null, ct).ConfigureAwait(false);
            else if (_queue.Count > 0)
            {
                await PlayQueueIndexAsync(0, null, ct).ConfigureAwait(false);
            }
            return;
        }

        var view = _view;
        var targetState = !IsPlaying;
        if (!targetState) YieldPreload();
        if (targetState) _mvHolds = false;
        var resumeAfterLoad = targetState && ViewingLocal &&
            (PendingLocalLoad is not null || CurrentTrack.IsLibraryWma() && LocalCache?.OpeningWma == true);
        var resumePos = PositionSeconds;
        var needReload = targetState && !resumeAfterLoad && ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop &&
                         (_engineStopped || _audioEngine.ReadClockSnapshot().DurationSeconds <= 0.1);
        if (needReload && QueueTotalCount > 0)
        {
            await ResumeSameTrackAsync(resumePos, ct).ConfigureAwait(false);
            return;
        }

        RunOnUi(() =>
        {
            IsPlaying = targetState;
            PlaybackStateChanged?.Invoke(this, targetState);
        });
        if (resumeAfterLoad) return;

        try
        {
            if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop)
            {
                if (targetState)
                {
                    await _audioEngine.PlayAsync(ct).ConfigureAwait(false);
                    var afterSnap = _audioEngine.ReadClockSnapshot();
                    if (afterSnap.IsPlaying == 0 && QueueTotalCount > 0 && CurrentTrack?.IsLibraryWma() != true)
                    {
                        await ResumeSameTrackAsync(resumePos, ct).ConfigureAwait(false);
                    }
                }
                else
                {
                    await _audioEngine.PauseAsync(ct).ConfigureAwait(false);
                    _ = ReportProgressAsync(force: true);
                }
            }
            else if (_apiClient is not null)
            {
                var sent = await SendRemoteAsync(targetState ? "play" : "pause", null, ct).ConfigureAwait(false);
                if (view != _view) return;
                if (!sent)
                {
                    RunOnUi(() =>
                    {
                        if (view != _view || IsPlaying != targetState) return;
                        IsPlaying = !targetState;
                        PlaybackStateChanged?.Invoke(this, IsPlaying);
                    });
                }
                else if (targetState)
                {
                    // 从暂停处接着走，进度不要把暂停那段也算进去
                    _remoteSnapshotBaseSeconds = PositionSeconds;
                    _remoteSnapshotSyncedUtc = _utcNowProvider();
                }
            }
        }
        catch (Exception ex)
        {
            TrackFerry.CoreBridge.Diagnostics.DiagLog.E("控制", $"{(targetState ? "播放" : "暂停")} → {ActiveOutputTarget.Name}", ex);
            if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop)
            {
                var snap = _audioEngine.ReadClockSnapshot();
                RunOnUi(() =>
                {
                    IsPlaying = snap.IsPlaying != 0;
                    PlaybackStateChanged?.Invoke(this, IsPlaying);
                });
            }
        }
    }

    private Task ResumeSameTrackAsync(double resumePos, CancellationToken ct)
    {
        TimeSpan? position = resumePos > 0.2 && resumePos < DurationSeconds - 1.0 ? TimeSpan.FromSeconds(resumePos) : null;
        if (_libraryQueue != null)
            return PlayLibraryIndexAsync(Math.Clamp(_libraryIndex, 0, _libraryCount - 1), position, ct, resume: true);
        if (!KeepQueuePosition()) return Task.CompletedTask;
        return PlayExplicitIndexAsync(Math.Clamp(CurrentQueueIndex, 0, _queue.Count - 1), position, ct, null, null, resume: true);
    }

    public async Task NextAsync(CancellationToken ct = default, bool isManual = true)
    {
        if (!ViewingLocal)
        {
            if (_apiClient == null) return;
            BeginRemoteSkip();
            if (!await SendRemoteAsync("next", null, ct).ConfigureAwait(false)) EndRemoteSwitch();
            return;
        }
        await AdvanceLocalAsync(ct, isManual, null).ConfigureAwait(false);
    }

    private LibraryPlaybackQueue? LocalLibrary => ViewingLocal ? _libraryQueue : _savedLibraryQueue;

    // 曲终始终推进本机。选好后才按当时的查看对象决定更新界面还是本机存档。
    private async Task AdvanceLocalAsync(CancellationToken ct, bool isManual, long? endedGeneration)
    {
        YieldPreload();
        var visible = ViewingLocal;
        var library = LocalLibrary;
        var (index, count) = library == null
            ? visible ? (CurrentQueueIndex, _queue.Count) : (_savedLocalQueueIndex, _savedLocalQueue?.Count ?? 0)
            : visible ? (_libraryIndex, _libraryCount) : (_savedLibraryIndex, _savedLibraryCount);
        if (count == 0) return;
        var mode = visible ? PlaybackMode : _savedMode;
        int next;
        if (visible && library == null && _clientQueue != null)
        {
            var change = _clientQueue.Navigate(mode, previous: false, isManual);
            ApplyOrder(change);
            next = change.Position;
        }
        else if ((library != null || !visible) && mode == PlaybackMode.Shuffle && index == count - 1 && count > 2)
        {
            if (visible) ArrangeLocal(shuffle: true);
            else if (library != null) _savedLibraryIndex = library.Arrange(index, true);
            else
            {
                var rows = _savedLocalQueue!;
                (rows[0], rows[index]) = (rows[index], rows[0]);
                Random.Shared.Shuffle(CollectionsMarshal.AsSpan(rows)[1..]);
            }
            next = 1;
        }
        else next = QueueRules.Next(count, index, mode, isManual, visible ? _shuffleSeed : _savedShuffleSeed);

        if (next < 0) await FinishLocalQueueAsync(ct, isManual).ConfigureAwait(false);
        else if (library != null) await PlayLibraryIndexAsync(next, null, ct, 1,
            mode is PlaybackMode.RepeatAll or PlaybackMode.Shuffle, endedGeneration: endedGeneration).ConfigureAwait(false);
        else await PlayExplicitIndexAsync(next, null, ct, null, endedGeneration).ConfigureAwait(false);
    }

    private Task FinishLocalQueueAsync(CancellationToken ct, bool isManual)
    {
        if (!isManual)
        {
            _ = ReportProgressAsync(force: true, finished: true);
            if (ViewingLocal) _playlistSessionMs = 0;
            else _savedPlaylistSessionMs = 0;
        }
        if (ViewingLocal) return StopAsync(ct);
        if (SleepOnLocal) CancelSleep();
        _savedLocalPlaying = false;
        _savedEngineStopped = true;
        _savedPosition = 0;
        return StopLocalAudioAsync(ct);
    }

    public async Task PreviousAsync(CancellationToken ct = default)
    {
        YieldPreload();
        if (ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop && _apiClient is not null)
        {
            BeginRemoteSkip();
            if (!await SendRemoteAsync("previous", null, ct).ConfigureAwait(false)) EndRemoteSwitch();
            return;
        }

        if (QueueTotalCount == 0) return;

        if (DisplayedPositionSeconds > (_homeAllowed ? 5.0 : 4.0))
        {
            await CommitSeekAsync(TimeSpan.Zero, ct).ConfigureAwait(false);
            return;
        }

        var prevIndex = _libraryQueue is null && _clientQueue is not null
            ? _clientQueue.Navigate(PlaybackMode, previous: true, isManual: true).Position
            : QueueRules.Previous(QueueTotalCount, _libraryQueue is null ? CurrentQueueIndex : _libraryIndex);
        if (_libraryQueue is not null) await PlayLibraryIndexAsync(prevIndex, null, ct, -1, true).ConfigureAwait(false);
        else await PlayQueueIndexAsync(prevIndex, null, ct).ConfigureAwait(false);
    }

    private void BeginRemoteCommand()
    {
        var request = Interlocked.Increment(ref _queueRequest);
        if (IsBuffering) RunOnUi(() => { if (request == Volatile.Read(ref _queueRequest)) IsBuffering = false; });
    }

    /// <summary>给当前远端输出发操作，随后重读设备状态。</summary>
    private async Task<bool> SendRemoteAsync(string action, long? positionMs, CancellationToken ct)
    {
        var target = ActiveOutputTarget;
        if (_apiClient is null || target.Kind == OutputTargetKind.LocalDesktop) return false;
        BeginRemoteCommand();
        ApiActionResult result;
        try
        {
            result = IsTvOrCast(target.Kind)
                ? await _apiClient.SendTvCommandAsync(target.Id, action, null, positionMs, ct).ConfigureAwait(false)
                : await _apiClient.SendSpeakerControlAsync(target.Id, action, null, ct, positionMs).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            result = new ApiActionResult(false, ex.Message);
        }
        if (ct.IsCancellationRequested || _disposed || target != ActiveOutputTarget) return false;
        _lastRemoteError = result.Ok ? null : result.Message;
        if (!result.Ok)
        {
            TrackFerry.CoreBridge.Diagnostics.DiagLog.W("控制", $"{action} → {target.Name} 没照做：{result.Message}");
            var why = string.IsNullOrWhiteSpace(result.Message) ? "没有响应" : result.Message;
            RunOnUi(() => StatusBanner = $"「{target.Name}」没照做：{why}");
        }
        RefreshRemoteSoon();
        return result.Ok;
    }

    /// <summary>远端刚收到操作：稍等它动起来再读一次状态，进度、歌名、播放状态跟上。</summary>
    private void RefreshRemoteSoon(int delayMs = 1500)
    {
        var view = _view;
        _ = Task.Run(async () =>
        {
            await Task.Delay(delayMs).ConfigureAwait(false);
            if (!_disposed && view == _view) await RefreshActiveRemoteSnapshotAsync().ConfigureAwait(false);
        });
    }

    public void CyclePlaybackMode()
    {
        PlaybackMode = QueueRules.Cycle(PlaybackMode);
        // 同网页：换到单曲循环不动顺序；换到随机把列表真打乱，换回顺序或循环排回原样
        if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop && PlaybackMode != PlaybackMode.RepeatOne)
            ArrangeLocal(PlaybackMode == PlaybackMode.Shuffle);
    }

    /// <summary>把本机队列按随机打乱或排回原顺序，「接下来」看到的就是真正要放的顺序。</summary>
    private void ArrangeLocal(bool shuffle)
    {
        if (_libraryQueue is { } library)
        {
            try
            {
                Interlocked.Increment(ref _queueRequest);
                _libraryIndex = library.Arrange(_libraryIndex, shuffle);
                ApplyLibraryPage(library.Read(Math.Max(0, _libraryIndex) / QueuePageSize * QueuePageSize, QueuePageSize));
            }
            catch (IOException) { StatusBanner = "曲库播放队列更新失败。"; }
            catch (InvalidDataException) { StatusBanner = "曲库播放队列更新失败。"; }
        }
        else if (_clientQueue is not null) ApplyOrder(_clientQueue.Arrange(shuffle));
    }

    private void ApplyOrder(ClientPlaybackQueue.Change change)
    {
        if (change.Order.Length == 0 || change.Order.Length != _queue.Count) return;
        var moved = change.Order.Select(at => _queue[at]).ToList();
        _queue.Clear();
        foreach (var track in moved) _queue.Add(track);
        CurrentQueueIndex = change.Current;
        // 换模式时已作废预测。点歌和切歌时重排仍需保留待核对的文件。
        NotifyQueueChanged(keepPrediction: true);
    }

    /// <summary>
    /// 用户按下进度条开始拖动：仅更新预览位置，不影响底层时钟。
    /// </summary>
    public void BeginScrub(double previewSeconds)
    {
        YieldPreload();
        _isUserScrubbing = true;
        _scrubPreviewSeconds = Math.Clamp(previewSeconds, 0, Math.Max(0, DurationSeconds));
        OnPropertyChanged(nameof(DisplayedPositionSeconds));
    }

    /// <summary>
    /// 拖动过程中更新预览位置。
    /// </summary>
    public void UpdateScrub(double previewSeconds)
    {
        if (!_isUserScrubbing) return;
        _scrubPreviewSeconds = Math.Clamp(previewSeconds, 0, Math.Max(0, DurationSeconds));
        OnPropertyChanged(nameof(DisplayedPositionSeconds));
    }

    /// <summary>
    /// 放弃这次拖动（拖到一半换了歌），显示回到真实进度。
    /// </summary>
    public void CancelScrub()
    {
        if (!_isUserScrubbing) return;
        _isUserScrubbing = false;
        OnPropertyChanged(nameof(DisplayedPositionSeconds));
    }

    private void CancelSeek()
    {
        var previous = Interlocked.Exchange(ref _seekOperation, null);
        previous?.Cancel();
        previous?.Dispose();
        _isUserScrubbing = _hasPendingSeek = false;
    }

    /// <summary>新定位、切歌或切换设备会取消前一次定位，迟到的结果不能重置进度。</summary>
    public async Task CommitSeekAsync(TimeSpan target, CancellationToken ct = default)
    {
        if (_disposed || ct.IsCancellationRequested) { CancelScrub(); return; }
        YieldPreload();
        CancelSeek();
        var clampedSec = Math.Clamp(target.TotalSeconds, 0, Math.Max(0, DurationSeconds));
        if (ViewingLocal && PendingLocalLoad is { } loading)
        {
            // 引擎里可能还是上一首。只把最后一次定位交给正在装的这首。
            loading.Seek = TimeSpan.FromSeconds(clampedSec);
            Position(clampedSec);
            return;
        }
        var operation = CancellationTokenSource.CreateLinkedTokenSource(ct);
        ct = operation.Token;
        _seekOperation = operation;
        var remote = !ViewingLocal;
        var before = remote && IsPlaying && _remoteSnapshotSyncedUtc != default
            ? _remoteSnapshotBaseSeconds + Math.Max(0, (_utcNowProvider() - _remoteSnapshotSyncedUtc).TotalSeconds)
            : PositionSeconds;
        _hasPendingSeek = true;
        _pendingSeekTargetSeconds = clampedSec;
        _pendingSeekStartedUtc = _utcNowProvider();
        _expectedSeekGeneration = _audioEngine.ReadClockSnapshot().SeekGeneration + 1;
        void Position(double seconds)
        {
            PositionSeconds = Math.Clamp(seconds, 0, Math.Max(0, DurationSeconds));
            OnPropertyChanged(nameof(DisplayedPositionSeconds));
            UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
        }
        Position(clampedSec);

        try
        {
            if (remote)
            {
                var seekTrack = CurrentTrack?.Id;
                var unsupported = seekTrack is not null && seekTrack == _remoteUnseekableTrackId;
                var sought = !unsupported && await SendRemoteAsync("seek", (long)(clampedSec * 1000), ct).ConfigureAwait(false);
                await RunOnUiAsync(() =>
                {
                    if (_seekOperation != operation) return;
                    _hasPendingSeek = false;
                    if (sought && !ct.IsCancellationRequested)
                    {
                        _remoteSnapshotBaseSeconds = clampedSec;
                        _remoteSnapshotSyncedUtc = _utcNowProvider();
                        Position(clampedSec);
                    }
                    else
                    {
                        if (!ct.IsCancellationRequested && (unsupported || _lastRemoteError?.Contains("不能拖动") == true))
                        {
                            _remoteUnseekableTrackId = seekTrack;
                            StatusBanner = UnseekableHint;
                        }
                        Position(before);
                    }
                }).ConfigureAwait(false);
                return;
            }

            var confirmed = await _audioEngine.SeekAsync(TimeSpan.FromSeconds(clampedSec), ct).ConfigureAwait(false);
            await RunOnUiAsync(() =>
            {
                if (_seekOperation != operation || !_hasPendingSeek || confirmed < _expectedSeekGeneration) return;
                _hasPendingSeek = false;
                Position(clampedSec);
            }).ConfigureAwait(false);
        }
        catch
        {
            await RunOnUiAsync(() =>
            {
                if (_seekOperation != operation) return;
                _hasPendingSeek = false;
                if (remote) Position(before);
                else SyncFromClock();
            }).ConfigureAwait(false);
        }
        finally
        {
            if (Interlocked.CompareExchange(ref _seekOperation, null, operation) == operation) operation.Dispose();
        }
    }

    public void SetVolume(float linearVolume)
    {
        var clamped = Math.Clamp(linearVolume, 0f, 1f);
        ShowVolume(clamped);
        if (ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop)
        {
            _audioEngine.SetVolume(clamped);
        }
        else if (_apiClient is not null)
        {
            var volPct = (int)Math.Round(clamped * 100);
            if (IsTvOrCast(ActiveOutputTarget.Kind))
                _ = _apiClient.SendTvCommandAsync(ActiveOutputTarget.Id, "volume", volPct);
            else
                _ = _apiClient.SendSpeakerControlAsync(ActiveOutputTarget.Id, "volume", volPct);
        }
    }

    public void ToggleMute()
    {
        if (IsMuted)
        {
            SetVolume(Math.Max(0.15f, _volumeBeforeMute));
        }
        else
        {
            _volumeBeforeMute = Volume > 0.01f ? Volume : 0.5f;
            SetVolume(0f);
        }
    }

    /// <summary>
    /// 仅切换当前查看/操控的设备视角，严禁擅自暂停本机或推送歌曲。
    /// </summary>
    public Task SwitchOutputTargetAsync(OutputTarget target, CancellationToken ct = default)
        => SelectOutputTargetAsync(target, ct);

    private double SavedLocalPosition => _savedEngineStopped || PendingLocalLoad is not null
        ? _savedPosition : _audioEngine.ReadClockSnapshot().PositionSeconds;

    private void SaveLocalView()
    {
        YieldPreload();
        _savedVolumeBeforeMute = _volumeBeforeMute;
        _savedLocalLyrics = CurrentLyrics;
        _savedPlaylistSessionMs = _playlistSessionMs;
        _savedMode = PlaybackMode;
        _savedVolume = Volume;
        _savedPlaylistId = ActivePlaylistId;
        _savedPosition = PositionSeconds;
        _savedEngineStopped = _engineStopped;
        _savedLocalTrack = CurrentTrack;
        _savedLocalQueue = _queue.ToList();
        _savedLocalQueueIndex = CurrentQueueIndex;
        _savedLocalPlaying = IsPlaying;
        _savedLocalDuration = DurationSeconds;
        _savedLibraryQueue?.Dispose();
        _savedLibraryQueue = _libraryQueue;
        _savedLibraryOffset = _libraryOffset;
        _savedLibraryIndex = _libraryIndex;
        _savedLibraryCount = _libraryCount;
        _savedShuffleSeed = _shuffleSeed;
        _libraryQueue = null;
        CloseLibraryQueue();
    }

    private void ResetOutputView()
    {
        _view = new();
        Interlocked.Increment(ref _queueRequest);
        CancelSeek();
        EndRemoteSwitch();
        Interlocked.Increment(ref _lyricsLoadGeneration);
        _remoteUnseekableTrackId = null;
        _remotePicks = null;
        ActiveRemoteSnapshot = null;
        RemoteQueueWanted = ListRules.Page;
        IsBuffering = false;
    }

    private void ShowVolume(float volume)
    {
        Volume = Math.Clamp(volume, 0f, 1f);
        IsMuted = Volume <= 0.0001f;
        if (!IsMuted) _volumeBeforeMute = Volume;
    }

    public async Task SelectOutputTargetAsync(OutputTarget target, CancellationToken ct = default)
    {
        if (!_homeAllowed && target.Kind != OutputTargetKind.LocalDesktop) return;
        var wasLocal = ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop;
        if (wasLocal && target.Kind != OutputTargetKind.LocalDesktop) SaveLocalView();
        if (!wasLocal || target.Kind != OutputTargetKind.LocalDesktop) ResetOutputView();
        ActiveOutputTarget = target;
        if (target.Kind == OutputTargetKind.LocalDesktop)
        {
            if (!wasLocal && _savedLocalQueue is not null)
            {
                PlaybackMode = _savedMode;
                ActivePlaylistId = _savedPlaylistId;
                _playlistSessionMs = _savedPlaylistSessionMs;
                _volumeBeforeMute = _savedVolumeBeforeMute;
                ShowVolume(_savedVolume);
                _engineStopped = _savedEngineStopped || _savedLocalTrack is null;
                PositionSeconds = _savedPosition;
                CloseLibraryQueue();
                _libraryQueue = _savedLibraryQueue;
                _savedLibraryQueue = null;
                _libraryCount = _savedLibraryCount;
                _libraryOffset = _savedLibraryOffset;
                _libraryIndex = _savedLibraryIndex;
                _shuffleSeed = _savedShuffleSeed;
                if (!_homeAllowed && _savedLocalQueue.Count == 0) _savedLocalQueueIndex = -1;
                if (_libraryQueue is null) ApplyExplicitQueue(_savedLocalQueue, _savedLocalQueueIndex);
                else ApplyLibraryPage(new(_libraryCount, _libraryOffset, _savedLocalQueue));
                CurrentTrack = _savedLocalTrack is { } saved ? SyncFavorite(saved) : null;
                IsPlaying = _savedLocalPlaying && !_engineStopped;
                DurationSeconds = _savedLocalDuration;
                CurrentLyrics = _savedLocalLyrics?.TrackId == CurrentTrack?.Id ? _savedLocalLyrics : null;
                if (CurrentLyrics is null && CurrentTrack is { } track) ReloadLyricsFor(track);
                UpdateLyricTracking(TimeSpan.FromSeconds(PositionSeconds));
                _savedLocalQueue = null;
                _savedLocalLyrics = null;
                CurrentTrackChanged?.Invoke(this, CurrentTrack);
                PlaybackStateChanged?.Invoke(this, IsPlaying);
                NotifyQueueChanged();
            }
            StatusBanner = "已切回本机桌面视角";
            SyncFromClock();
            return;
        }

        StatusBanner = $"正在查看「{target.Name}」（未推歌）";
        // 先清掉上一台设备的歌、进度和列表，读到这台的真实状态再显示；不然页面一直停在上一台
        ActivePlaylistId = null;
        ShowRemoteIdle(target);
        await RefreshActiveRemoteSnapshotAsync(ct).ConfigureAwait(false);
    }

    private int _lyricsLoadGeneration;

    /// <summary>在 UI 线程调用：清掉旧歌词，后台拉这首的歌词，拉回来时还是这首才用。</summary>
    private void ReloadLyricsFor(TrackItem track)
    {
        var gen = Interlocked.Increment(ref _lyricsLoadGeneration);
        CurrentLyrics = null;
        ActiveLyricLineIndex = -1;
        ActiveLyricLineProgress = 0;
        if (track.Id.StartsWith("remote:", StringComparison.Ordinal)) return;
        _ = Task.Run(async () =>
        {
            LyricDocument? lyrics = null;
            try { lyrics = await _repository.GetLyricsAsync(track.Id, CancellationToken.None).ConfigureAwait(false); }
            catch { }
            RunOnUi(() =>
            {
                if (gen != Volatile.Read(ref _lyricsLoadGeneration) || CurrentTrack?.Id != track.Id) return;
                CurrentLyrics = LocalLyrics(track, lyrics);
                UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
            });
        });
    }

    /// <summary>在 UI 线程调用：远端设备没在放。歌、进度、歌词、列表都清掉，显示成「没在放」。</summary>
    private void ShowRemoteIdle(OutputTarget target)
    {
        _remotePicks = null;
        var idleId = $"remote:{target.Id}:idle";
        IsPlaying = false;
        PlaybackStateChanged?.Invoke(this, false);
        PositionSeconds = 0;
        BufferedSeconds = 0;
        IsBuffering = false;
        CancelSeek();
        _remoteSnapshotBaseSeconds = 0;
        _remoteSnapshotSyncedUtc = _utcNowProvider();
        OnPropertyChanged(nameof(DisplayedPositionSeconds));
        if (_queue.Count > 0 || _libraryQueue is not null)
        {
            CloseLibraryQueue();
            ApplyExplicitQueue(Array.Empty<TrackItem>(), -1);
            NotifyQueueChanged();
        }
        if (CurrentTrack?.Id == idleId) return;
        Interlocked.Increment(ref _lyricsLoadGeneration);
        CurrentLyrics = null;
        ActiveLyricLineIndex = -1;
        ActiveLyricLineProgress = 0;
        DurationSeconds = 1;
        CurrentTrack = new TrackItem(idleId, "没在放", "remote", target.Name, "remote", target.Name,
            TimeSpan.Zero, "", 0, 0, 0, null, 0, 0, false, false, false, "远端", "");
        CurrentTrackChanged?.Invoke(this, CurrentTrack);
    }

    /// <summary>让远端换成这首了：读到它真的换过来（或等太久）之前，旧状态不往界面上放。</summary>
    private void ExpectRemoteTitle(string title)
    {
        _remoteLeavingTitle = null;
        _remoteExpectTitle = string.IsNullOrWhiteSpace(title) ? null : title;
        _remoteExpectUntilUtc = _utcNowProvider().AddSeconds(25);
        RunOnUi(() => IsSwitchingTrack = true);
    }

    /// <summary>让远端切上一首/下一首：歌名变了才算换过来，这之前放过场。</summary>
    private void BeginRemoteSkip()
    {
        CancelSeek();
        _remoteExpectTitle = null;
        _remoteLeavingTitle = CurrentTrack?.Title;
        _remoteExpectUntilUtc = _utcNowProvider().AddSeconds(15);
        RunOnUi(() => IsSwitchingTrack = true);
    }

    private void EndRemoteSwitch()
    {
        _remoteExpectTitle = null;
        _remoteLeavingTitle = null;
        RunOnUi(() => IsSwitchingTrack = false);
    }

    // 同一首歌可以排两次。单纯刷新列表或音量不能打断这次定位。
    private static bool RemoteEntryChanged(RemotePlaybackSnapshotModel? before, RemotePlaybackSnapshotModel now)
    {
        if (before is not { Active: true }) return false;
        if (before.RunId > 0 && now.RunId > 0) return before.RunId != now.RunId;
        if (before.Entry is { Length: > 0 } && now.Entry is { Length: > 0 }) return before.Entry != now.Entry;
        return before.CurrentIndex >= 0 && now.CurrentIndex >= 0 && before.CurrentIndex != now.CurrentIndex &&
            before.Queue.Select(t => t.Id).SequenceEqual(now.Queue.Select(t => t.Id));
    }

    public async Task RefreshActiveRemoteSnapshotAsync(CancellationToken ct = default)
    {
        var view = _view;
        var target = ActiveOutputTarget;
        var api = _apiClient;
        if (_disposed || !_homeAllowed || target.Kind == OutputTargetKind.LocalDesktop || api is null) return;
        if (Interlocked.Exchange(ref view.RefreshBusy, 1) == 1)
        {
            Interlocked.Exchange(ref view.RefreshPending, 1);
            return;
        }
        try
        {
            using var operation = CancellationTokenSource.CreateLinkedTokenSource(ct, _remoteOperations.Token);
            ct = operation.Token;
            var snap = await api.GetRemotePlaybackSnapshotAsync(target.Kind, target.Id, RemoteQueueWanted, ct).ConfigureAwait(false);
            if (view != _view || _disposed || ct.IsCancellationRequested) return;

            // S1：通过 UI 线程派发器统一更新 ObservableCollection 与 ObservableProperty，杜绝 WinUI 3 RPC_E_WRONG_THREAD 崩溃
            await RunOnUiAsync(() =>
            {
                if (_disposed || view != _view || api != _apiClient || ct.IsCancellationRequested || !_homeAllowed ||
                    ActiveOutputTarget.Id != target.Id || ActiveOutputTarget.Kind != target.Kind) return;
                if (snap is null) return; // 读失败：保留现在显示的，下一轮再读
                var waitingFor = _utcNowProvider() < _remoteExpectUntilUtc && (
                    _remoteExpectTitle is { } expect && !string.Equals(snap.Title, expect, StringComparison.OrdinalIgnoreCase) ||
                    _remoteLeavingTitle is { } leaving && (string.IsNullOrWhiteSpace(snap.Title) || string.Equals(snap.Title, leaving, StringComparison.OrdinalIgnoreCase)));
                if (waitingFor)
                {
                    // 还没换过来：旧状态不往界面上放，过场动画接着放，很快再读
                    ShowVolume(snap.Volume / 100f);
                    RefreshRemoteSoon(800);
                    return;
                }
                EndRemoteSwitch();
                var changedEntry = RemoteEntryChanged(ActiveRemoteSnapshot, snap);
                ActiveRemoteSnapshot = snap;
                if (snap.Mode != null) PlaybackMode = CoreMusicRepository.RemoteMode(snap.Mode);
                if (!snap.Active)
                {
                    ShowVolume(snap.Volume / 100f);
                    ShowRemoteIdle(target);
                    StatusBanner = $"正在查看「{target.Name}」· 当前空闲";
                    return;
                }
                var prevTrackId = CurrentTrack?.Id;
                // 读状态前一直在按本地时钟往前推的位置；读回来的位置是服务端几秒前算的，比它落后一点是正常的
                var wasRunning = IsPlaying && _remoteSnapshotSyncedUtc != default;
                var ours = _remoteSnapshotBaseSeconds + Math.Max(0, (_utcNowProvider() - _remoteSnapshotSyncedUtc).TotalSeconds);
                var sameSong = !changedEntry && !string.IsNullOrWhiteSpace(snap.Title) && CurrentTrack is { } was
                    && string.Equals(was.Title, snap.Title, StringComparison.OrdinalIgnoreCase);

                ShowVolume(snap.Volume / 100f);
                IsPlaying = snap.IsPlaying;
                PlaybackStateChanged?.Invoke(this, snap.IsPlaying);

                var durSec = snap.DurationMs > 0 ? snap.DurationMs / 1000.0 : 0;
                if (durSec > 0) DurationSeconds = durSec;
                if (snap.PositionMs >= 0)
                {
                    var posSec = snap.PositionMs / 1000.0;
                    // 同一首、一直在放、只差几秒：沿用本地推算的位置，不往回拉——往回拉一次进度条就像停住几秒
                    if (wasRunning && snap.IsPlaying && sameSong && !_hasPendingSeek && Math.Abs(ours - posSec) < 8)
                        posSec = ours;
                    PositionSeconds = posSec;
                    _remoteSnapshotBaseSeconds = posSec;
                }
                else
                {
                    // 这次读不到进度：从刚才算出来的位置接着走，不跳回 0
                    _remoteSnapshotBaseSeconds = PositionSeconds;
                }
                _remoteSnapshotSyncedUtc = _utcNowProvider();
                OnPropertyChanged(nameof(DisplayedPositionSeconds));

                var matchIdx = snap.CurrentIndex >= 0 && snap.CurrentIndex < snap.Queue.Count
                    ? snap.CurrentIndex
                    : snap.Queue.ToList().FindIndex(t =>
                        !string.IsNullOrWhiteSpace(snap.Title) &&
                        string.Equals(t.Title, snap.Title, StringComparison.OrdinalIgnoreCase));
                // 队列里找不到正在放的歌（/queue 只给接下来的歌）：不拿第一首冒充，下面按歌名显示
                if (snap.Queue.Count > 0 && (matchIdx >= 0 || string.IsNullOrWhiteSpace(snap.Title)))
                {
                    var selected = Math.Max(0, matchIdx);
                    // 进度轮询不重建相同的队列，保留列表位置和当前行。跳转凭据仍逐次更新。
                    var changed = _libraryQueue is not null || selected != CurrentQueueIndex || !_queue.SequenceEqual(snap.Queue);
                    if (changed)
                    {
                        CloseLibraryQueue();
                        ApplyExplicitQueue(snap.Queue, selected);
                    }
                    _remotePicks = snap.Picks is { } pk && pk.Count == _queue.Count ? pk : null;
                    if (CurrentTrack != _queue[CurrentQueueIndex])
                    {
                        CurrentTrack = _queue[CurrentQueueIndex];
                        CurrentTrackChanged?.Invoke(this, CurrentTrack);
                    }
                    if (changed) NotifyQueueChanged();
                }
                else if (!string.IsNullOrWhiteSpace(snap.Title))
                {
                    var remoteTrack = new TrackItem(
                        $"remote:{target.Id}:{snap.Title}",
                        snap.Title,
                        "remote",
                        string.IsNullOrWhiteSpace(snap.Artist) ? target.Name : snap.Artist,
                        "remote",
                        target.Name,
                        TimeSpan.FromMilliseconds(Math.Max(0, snap.DurationMs)),
                        "STREAM",
                        0, 0, 0, null, 0, 0, false, false, false, "远端", "");
                    if (snap.Queue.Count == 0 && _queue.Count > 0)
                    {
                        CloseLibraryQueue();
                        ApplyExplicitQueue(Array.Empty<TrackItem>(), -1);
                        NotifyQueueChanged();
                    }
                    if (CurrentTrack?.Id != remoteTrack.Id)
                    {
                        CurrentTrack = remoteTrack;
                        CurrentTrackChanged?.Invoke(this, CurrentTrack);
                    }
                }

                // 音箱自己切了歌（下一首、放完、语音点歌）：歌词跟着换，不然一直停在上一首
                if (CurrentTrack is { } nowTrack && nowTrack.Id != prevTrackId)
                {
                    CancelSeek();
                    ReloadLyricsFor(nowTrack);
                }
                else if (changedEntry) CancelSeek();
                UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));

                if (snap.Active)
                {
                    var songDesc = string.IsNullOrWhiteSpace(snap.Title) ? "远端队列" : $"{snap.Title} - {snap.Artist}";
                    StatusBanner = $"正在查看「{target.Name}」· {(snap.IsPlaying ? "播放中" : "暂停")}：{songDesc}";
                }
                else
                {
                    StatusBanner = $"正在查看「{target.Name}」· 当前空闲";
                }
            });
        }
        catch { }
        finally
        {
            Interlocked.Exchange(ref view.RefreshBusy, 0);
            if (Interlocked.Exchange(ref view.RefreshPending, 0) != 0 && view == _view && !_disposed)
                RefreshRemoteSoon(250);
        }
    }

    private string? _handoffNotice;

    public string HandoffMessage(OutputTarget target, bool ok) => _handoffNotice ??
        (ok ? $"已接力至「{target.Name}」" : HandoffRefusal(target) ?? "未确认完整接力，请检查设备状态并重试");

    /// <summary>
    /// 显式将当前曲目与队列接力推送到指定输出目标（本机 / 小爱音箱 / Android TV / DLNA）。
    /// </summary>
    public async Task<bool> HandoffCurrentToTargetAsync(OutputTarget target, CancellationToken ct = default)
    {
        _handoffNotice = null;
        if (!_homeAllowed) return false;
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(ct, _remoteOperations.Token);
        ct = operation.Token;
        Interlocked.Increment(ref _handingOff);
        DiscardPrediction();
        try { return await HandoffIfCurrentAsync(target, ct).ConfigureAwait(false); }
        catch (OperationCanceledException) { return false; }
        catch (Exception ex) when (ex is IOException or InvalidDataException or System.Text.Json.JsonException or
            InvalidOperationException or KeyNotFoundException)
        {
            _handoffNotice = ex is InvalidDataException ? ex.Message : "无法确认完整队列，保留原播放设备，请重试";
            RunOnUi(() => StatusBanner = _handoffNotice);
            return false;
        }
        finally { Interlocked.Decrement(ref _handingOff); }
    }

    private static string TvQueueNotice(int count) => count > ListRules.MaxQueue
        ? $"共 {count:N0} 首，电视本次播放 {ListRules.MaxQueue:N0} 首" : $"电视本次最多播放 {ListRules.MaxQueue:N0} 首";

    public string? HandoffRefusal(OutputTarget target)
    {
        bool saved = !ViewingLocal && target.Id == ActiveOutputTarget.Id && target.Kind == ActiveOutputTarget.Kind;
        if (!ViewingLocal && !saved && ActiveRemoteSnapshot is { Whole: false } && _repository is not CoreMusicRepository)
            return "当前连接不能接力超过 20,000 首的列表，原设备继续播放";
        return null;
    }

    private static (IReadOnlyList<TrackItem> Rows, int Index) FullRemote(RemotePlaybackSnapshotModel snap)
    {
        var rows = snap.HandoffQueue ?? snap.Queue;
        int index = snap.HandoffQueue == null ? snap.CurrentIndex : snap.HandoffIndex;
        if (!snap.Whole || index < 0 || index >= rows.Count || !rows[index].CanPlay ||
            rows.Any(t => !t.CanPlay || t.Id.Length == 0 || t.Id.StartsWith("remote-", StringComparison.Ordinal) ||
                t.Id.StartsWith("remote:", StringComparison.Ordinal)) ||
            snap.HandoffQueue == null && (snap.Left > 0 || snap.Total > rows.Count))
            throw new InvalidDataException("设备没有返回完整队列，原设备继续播放");
        return (rows, index);
    }

    private bool SameRemoteSource(long request, RemotePlaybackSnapshotModel? source, string id) =>
        request == Volatile.Read(ref _queueRequest) && ActiveRemoteSnapshot is { } now &&
        !RemoteEntryChanged(source, now) && CurrentTrack?.Id == id;

    private async Task<bool> HandoffIfCurrentAsync(OutputTarget target, CancellationToken ct)
    {
        var previous = ActiveOutputTarget;
        var view = _view;
        if (HandoffRefusal(target) is { } refusal)
        {
            RunOnUi(() => StatusBanner = refusal);
            return false;
        }
        if (target.Kind == OutputTargetKind.LocalDesktop && previous.Kind != OutputTargetKind.LocalDesktop)
            return await HandoffBackToLocalAsync(previous, target, ct).ConfigureAwait(false);
        if (CurrentTrack is null) return false;

        if (target.Kind == OutputTargetKind.LocalDesktop)
        {
            ActiveOutputTarget = target;
            StatusBanner = "已切回本机高解析输出";
            return true;
        }

        var fromLocal = previous.Kind == OutputTargetKind.LocalDesktop || previous.Id == target.Id && previous.Kind == target.Kind;
        var generation = fromLocal ? Volatile.Read(ref _playRequestGeneration) : 0;
        var sourceSnapshot = fromLocal ? null : ActiveRemoteSnapshot;
        if (!fromLocal && sourceSnapshot is null) return false;
        if (sourceSnapshot != null && _repository is CoreMusicRepository)
            _ = CoreMusicRepository.OutputSource(previous, sourceSnapshot);
        var selected = previous.Kind != OutputTargetKind.LocalDesktop && fromLocal ? _savedLocalTrack : CurrentTrack;
        if (selected is null || selected.Id.StartsWith("remote:", StringComparison.Ordinal)) return false;
        var title = selected.Title;
        var saved = fromLocal && previous.Kind != OutputTargetKind.LocalDesktop;
        IReadOnlyList<TrackItem> queue = saved ? _savedLocalQueue ?? new List<TrackItem> { selected } :
            _queue.Count > 0 ? _queue.ToList() : new[] { selected };
        var idx = queue.Count > 0 ? Math.Clamp(saved ? _savedLocalQueueIndex : CurrentQueueIndex, 0, queue.Count - 1) : 0;
        var current = saved ? _savedLibraryIndex : _libraryIndex;
        var savedAt = _savedLocalQueueIndex;
        var revision = QueueRevision;
        var request = Volatile.Read(ref _queueRequest);
        // 文件夹视频借用声卡会暂停音乐，但仍保留这次接力。按来源检查播放意图。
        bool SourcePlaying() => fromLocal ? LocalPlaying || _mvHolds : IsPlaying;
        var wasPlaying = SourcePlaying();
        var repository = _repository as CoreMusicRepository;
        var account = repository?.AccountGeneration;
        // 暂停来源之后不再比较播放状态，仍要确认接力的是同一次播放。
        bool SameSource() => !ct.IsCancellationRequested && view == _view && account == repository?.AccountGeneration &&
            (fromLocal ? generation == Volatile.Read(ref _playRequestGeneration) : SameRemoteSource(request, sourceSnapshot, selected.Id));
        bool Current() => SameSource() && SourcePlaying() == wasPlaying &&
            (!fromLocal || request == Volatile.Read(ref _queueRequest) && (saved
                ? _savedLocalTrack == selected && _savedLibraryIndex == current && _savedLocalQueueIndex == savedAt
                : revision == QueueRevision));
        if ((saved ? _savedLibraryQueue : _libraryQueue) is { } library && current >= 0)
        {
            queue = await Task.Run(() => library.Complete(ct), ct).ConfigureAwait(false);
            idx = current;
        }
        else if (sourceSnapshot is { Whole: true }) (queue, idx) = FullRemote(sourceSnapshot);
        if (!Current() || idx < 0 || idx >= queue.Count || queue[idx].Id != selected.Id) return false;
        var from = saved ? SavedLocalPosition : DisplayedPositionSeconds;
        var mode = sourceSnapshot?.Mode ?? MapModeToApi(saved ? _savedMode : PlaybackMode);
        var playlist = saved ? _savedPlaylistId : fromLocal ? ActivePlaylistId : sourceSnapshot?.PlaylistId;
        RunOnUi(() => { if (view == _view) StatusBanner = $"正在等待「{target.Name}」确认播放"; });
        Func<Task<bool>>? undo = null;
        bool ok;
        string? note = null;
        if (sourceSnapshot is { Whole: false } && repository != null)
            ok = await repository.SendRelayAsync(target.Kind, target.Id, CoreMusicRepository.OutputSource(previous, sourceSnapshot),
                TimeSpan.FromSeconds(from), mode, null, playlist, repository.AccountGeneration, ct, rollback => undo = rollback, message => note = message).ConfigureAwait(false);
        else if (repository != null)
            ok = await repository.SendQueueAsync(target.Kind, target.Id, queue, idx, TimeSpan.FromSeconds(from),
                mode, null, playlist, ct, rollback => undo = rollback, message => note = message).ConfigureAwait(false);
        else
            ok = await _repository.HandoffToRemoteAsync(target.Kind, target.Id, queue, idx, TimeSpan.FromSeconds(from),
                mode, null, playlist, ct, message => note = message).ConfigureAwait(false);
        async Task UndoTargetAsync()
        {
            if (!ok) return;
            var paused = undo != null && await undo().ConfigureAwait(false);
            if (!paused) await RunOnUiAsync(() =>
            {
                if (view == _view && account == repository?.AccountGeneration)
                    StatusBanner = _handoffNotice = $"接力已取消，「{target.Name}」未确认暂停";
            }).ConfigureAwait(false);
        }
        if (!Current())
        {
            await UndoTargetAsync().ConfigureAwait(false);
            return false;
        }
        if (!ok)
        {
            _handoffNotice = note ?? $"「{target.Name}」未确认完整接力，可能不支持此列表，保留原播放设备";
            RunOnUi(() => StatusBanner = _handoffNotice);
            return false;
        }
        var releaseFailed = false;
        var applied = false;
        try
        {
            if (fromLocal)
            {
                // 远端确认接手后，本机仍保留同一首歌。先撤销 MV 的续播资格，再等本机停稳。
                Volatile.Write(ref _mvReleasing, generation);
                Interlocked.Increment(ref _mvHandoff);
                await _audioEngine.PauseAsync(ct).ConfigureAwait(false);
            }
            else if (previous.Id != target.Id && _apiClient is not null)
            {
                var stopped = await _apiClient.PauseSourceAsync(previous, sourceSnapshot!, ct).ConfigureAwait(false);
                releaseFailed = !stopped.Ok;
            }
            if (releaseFailed && target.Kind == OutputTargetKind.AndroidTv) return false;
            await RunOnUiAsync(Apply).ConfigureAwait(false);
            return applied;
        }
        finally
        {
            if (fromLocal) Interlocked.CompareExchange(ref _mvReleasing, -1, generation);
            if (!applied) await UndoTargetAsync().ConfigureAwait(false);
        }

        void Apply()
        {
            if (!SameSource()) return;
            if (previous.Kind == OutputTargetKind.LocalDesktop) SaveLocalView();
            if (!fromLocal && _sleepTarget?.Id == previous.Id && _sleepTarget.Kind == previous.Kind) CancelSleep();
            if (fromLocal) { _savedLocalPlaying = false; if (SleepOnLocal) CancelSleep(); }
            ResetOutputView();
            ActiveOutputTarget = target;
            ActivePlaylistId = null;
            ExpectRemoteTitle(title);
            AfterRemotePush(target, true, title, from);
            if (note != null) StatusBanner = _handoffNotice = note;
            if (releaseFailed) StatusBanner = _handoffNotice = "目标已接力，原设备暂停失败";
            else if (target.Kind == OutputTargetKind.AndroidTv && (sourceSnapshot is { Whole: false } || queue.Count > ListRules.MaxQueue))
                StatusBanner = _handoffNotice = TvQueueNotice(sourceSnapshot?.Total ?? queue.Count);
            applied = true;
        }
    }

    /// <summary>
    /// 显式推送单曲或整张歌单/专辑队列到任意远端设备（音箱 / 电视 / DLNA）。
    /// </summary>
    public async Task<bool> PushQueueToTargetAsync(OutputTarget target, IReadOnlyList<TrackItem> tracks, int startIndex = -1, string? listName = null, string? playlistId = null, TimeSpan? startPosition = null, CancellationToken ct = default, bool ordered = false)
    {
        if (tracks.Any(track => !track.CanPlay))
        {
            var requested = Math.Clamp(startIndex, 0, tracks.Count - 1);
            if (!tracks[requested].CanPlay) startPosition = null;
            if (startIndex >= 0) startIndex = tracks.Take(requested).Count(track => track.CanPlay);
            tracks = tracks.Where(track => track.CanPlay).ToArray();
            if (startIndex >= tracks.Count) startIndex = 0;
        }
        if (tracks.Count == 0) return false;
        if (target.Kind == OutputTargetKind.LocalDesktop)
        {
            if (!ViewingLocal) await SelectOutputTargetAsync(target, ct);
            else ActiveOutputTarget = target;
            await PlayQueueAsync(tracks, startIndex, playlistId, startPosition, ct, ordered).ConfigureAwait(false);
            return true;
        }
        var pos = startPosition is { TotalMilliseconds: > 0 } p ? p : TimeSpan.Zero;
        var index = Math.Clamp(startIndex, 0, tracks.Count - 1);
        return await PushRemoteAsync(target, tracks[index].Title, tracks.Count, pos, (token, notice) =>
            _repository.HandoffToRemoteAsync(target.Kind, target.Id, tracks, startIndex < 0 ? -1 : index, pos,
                MapModeToApi(ordered ? PlaybackMode.Sequential : PlaybackMode), listName, playlistId, token, notice), ct).ConfigureAwait(false);
    }

    private async Task<bool> PushRemoteAsync(OutputTarget target, string title, int count, TimeSpan pos,
        Func<CancellationToken, Action<string>, Task<bool>> send, CancellationToken ct)
    {
        if (!_homeAllowed) return false;
        DiscardPrediction();
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(ct, _remoteOperations.Token);
        ct = operation.Token;
        var view = _view;
        if (ActiveOutputTarget.Id == target.Id && ActiveOutputTarget.Kind == target.Kind)
        {
            BeginRemoteCommand();
            ExpectRemoteTitle(title);
        }
        bool ok;
        string? note = null;
        Interlocked.Increment(ref _handingOff);
        try { ok = await send(ct, message => note = message).ConfigureAwait(false); }
        finally { Interlocked.Decrement(ref _handingOff); }
        if (ct.IsCancellationRequested) return false;
        await RunOnUiAsync(() =>
        {
            if (_disposed || view != _view || ct.IsCancellationRequested) return;
            if (ActiveOutputTarget.Id == target.Id && ActiveOutputTarget.Kind == target.Kind)
            {
                // 等待推送时原歌仍能定位。只在当前设备确认接手时一起换掉旧定位和进度基准。
                if (ok) CancelSeek();
                AfterRemotePush(target, ok, title, pos.TotalSeconds);
            }
            else
                StatusBanner = ok ? $"已推送到「{target.Name}」" : $"推送到「{target.Name}」失败";
            if (note != null) StatusBanner = note;
            else if (count > ListRules.MaxQueue && target.Kind == OutputTargetKind.AndroidTv)
                StatusBanner = ok ? TvQueueNotice(count) : "电视未确认播放，请检查设备和服务端版本";
            else if (!ok && count > ListRules.MaxQueue)
                StatusBanner = "未确认完整列表，需支持播放会话的服务端和可接收超长队列的设备";
        }).ConfigureAwait(false);
        return ok;
    }

    /// <summary>
    /// 从音箱 / 电视切回本机：从远端放到的那首、那个位置接着放。
    /// 先在本机装好、跳到位置、开始放，最后才把输出切成本机——中间界面仍按远端进度走，
    /// 不会读到本机播放器停着的旧位置（原来就是这样被当成从 0 开始）。
    /// </summary>
    private async Task<bool> HandoffBackToLocalAsync(OutputTarget previous, OutputTarget local, CancellationToken ct)
    {
        var track = CurrentTrack;
        var snapshot = ActiveRemoteSnapshot;
        if (track == null || track.Id.StartsWith("remote:", StringComparison.Ordinal) || track.IsMissing) return false;
        if (snapshot is null) return false;
        if (_repository is CoreMusicRepository) _ = CoreMusicRepository.OutputSource(previous, snapshot);
        var view = _view;
        var request = Volatile.Read(ref _queueRequest);
        IReadOnlyList<TrackItem> rows;
        int index;
        if (!snapshot.Whole && _repository is CoreMusicRepository core)
        {
            RunOnUi(() => StatusBanner = "正在读取完整队列…");
            var session = await core.ReceiveQueueAsync(previous, snapshot, ct).ConfigureAwait(false);
            (rows, index) = (session.Tracks, session.Index);
        }
        else
        {
            (rows, index) = FullRemote(snapshot);
            if (_repository is CoreMusicRepository repository)
                rows = await repository.FillHandoffFormatsAsync(rows, ct).ConfigureAwait(false);
        }
        if (index < 0 || index >= rows.Count || rows[index].Id != track.Id) return false;
        track = rows[index];
        var paged = rows.Count > QueuePageSize ? await Task.Run(() => new SelectionPlaybackQueue(rows), ct).ConfigureAwait(false) : null;
        bool SameSource() => !ct.IsCancellationRequested && view == _view && !_disposed &&
            SameRemoteSource(request, snapshot, track.Id);
        if (!SameSource()) return false;
        var from = DisplayedPositionSeconds;
        var resume = IsPlaying;
        var generation = Interlocked.Increment(ref _playRequestGeneration);
        bool Current() => SameSource() && generation == Volatile.Read(ref _playRequestGeneration);
        var at = TimeSpan.FromSeconds(Math.Max(0, from));
        try
        {
            var quality = _routeManager.ResolveEffectiveQuality();
            await LoadLocalAudioAsync(track, quality, Current, ct).ConfigureAwait(false);
            if (!Current()) return false;
            if (at.TotalSeconds > 0.1) await _audioEngine.SeekAsync(at, ct).ConfigureAwait(false);
            if (!Current()) return false;
            if (resume)
            {
                await _audioEngine.PlayAsync(ct).ConfigureAwait(false);
                var deadline = Environment.TickCount64 + 12000;
                while (_audioEngine.ReadClockSnapshot().IsPlaying == 0)
                {
                    if (generation != Volatile.Read(ref _playRequestGeneration)) return false;
                    if (Environment.TickCount64 >= deadline)
                    {
                        await _audioEngine.PauseAsync(ct).ConfigureAwait(false);
                        throw new TimeoutException("本机未确认起播");
                    }
                    await Task.Delay(40, ct).ConfigureAwait(false);
                }
            }
            else await _audioEngine.PauseAsync(ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            TrackFerry.CoreBridge.Diagnostics.DiagLog.E("播放", $"切回本机加载「{track.Title}」失败", ex);
            if (ex is OfflinePlaybackException) _handoffNotice = ex.Message;
            RunOnUi(() => StatusBanner = ex is OfflinePlaybackException ? ex.Message : "切回本机失败");
            return false;
        }
        if (generation != Volatile.Read(ref _playRequestGeneration) || _disposed) return false;
        if (!Current())
        {
            await _audioEngine.PauseAsync(CancellationToken.None).ConfigureAwait(false);
            return false;
        }
        var pauseFailed = resume && _apiClient != null && (snapshot == null ||
            !(await _apiClient.PauseSourceAsync(previous, snapshot, ct).ConfigureAwait(false)).Ok);
        TrackFerry.CoreBridge.Diagnostics.DiagLog.I("播放", $"从 {previous.Name} 切回本机：「{track.Title}」{at:m\\:ss} 起");
        var applied = false;
        await RunOnUiAsync(() =>
        {
            if (!Current()) return;
            // 切回后就是本机在放这首：不再恢复切出去之前的本机队列
            _savedLocalQueue = null;
            _savedLocalTrack = null;
            _savedLocalLyrics = null;
            _savedLibraryQueue?.Dispose();
            _savedLibraryQueue = null;
            _engineStopped = false;
            _volumeBeforeMute = _savedVolumeBeforeMute;
            ShowVolume(_savedVolume);
            ResetOutputView();
            ActiveOutputTarget = local;
            if (SleepOnLocal || _sleepTarget?.Id == previous.Id && _sleepTarget.Kind == previous.Kind) CancelSleep();
            track = SyncFavorite(track);
            CurrentTrack = track;
            CurrentTrackChanged?.Invoke(this, track);
            CloseLibraryQueue();
            if (snapshot.Mode != null) PlaybackMode = CoreMusicRepository.RemoteMode(snapshot.Mode);
            if (paged != null)
            {
                _libraryQueue = paged;
                _libraryIndex = index;
                ApplyLibraryPage(paged.Read(index / QueuePageSize * QueuePageSize, QueuePageSize));
            }
            else
            {
                ApplyExplicitQueue(rows, index);
                NotifyQueueChanged();
            }
            Volatile.Write(ref _history, new LocalHistory(generation));
            if (CurrentLyrics?.TrackId != track.Id) ReloadLyricsFor(track);
            ActivePlaylistId = snapshot?.PlaylistId;
            _playlistSessionMs = _utcNowProvider().ToUnixTimeMilliseconds();
            applied = true;
            PositionSeconds = at.TotalSeconds;
            IsPlaying = resume;
            PlaybackStateChanged?.Invoke(this, resume);
            if (pauseFailed) _handoffNotice = "已切回本机，原设备暂停失败";
            StatusBanner = _handoffNotice ?? "已切回本机";
            OnPropertyChanged(nameof(DisplayedPositionSeconds));
        });
        if (!applied && !_disposed && generation == Volatile.Read(ref _playRequestGeneration))
            await _audioEngine.PauseAsync(CancellationToken.None).ConfigureAwait(false);
        return applied;
    }

    /// <summary>
    /// 推到当前查看的远端之后：进度从推的位置起算、标成在放，几秒后按远端真实状态校正；失败记日志并提示。
    /// </summary>
    private void AfterRemotePush(OutputTarget target, bool ok, string title, double fromSeconds)
    {
        if (ok)
        {
            TrackFerry.CoreBridge.Diagnostics.DiagLog.I("播放", $"「{title}」推到 {target.Name}，从 {TimeSpan.FromSeconds(fromSeconds):m\\:ss} 起");
            _remoteSnapshotBaseSeconds = fromSeconds;
            _remoteSnapshotSyncedUtc = _utcNowProvider();
            // 服务端已确认响起来了：再给几秒让状态赶上，歌名对不上（各平台写法不同）也不一直挡着
            if (_remoteExpectTitle is not null)
                _remoteExpectUntilUtc = _utcNowProvider().AddSeconds(6);
            RunOnUi(() =>
            {
                StatusBanner = $"已推到「{target.Name}」";
                IsPlaying = true;
                PlaybackStateChanged?.Invoke(this, true);
                PositionSeconds = fromSeconds;
                OnPropertyChanged(nameof(DisplayedPositionSeconds));
                UpdateLyricTracking(TimeSpan.FromSeconds(fromSeconds));
            });
            RefreshRemoteSoon(2500);
        }
        else
        {
            EndRemoteSwitch();
            TrackFerry.CoreBridge.Diagnostics.DiagLog.W("播放", $"「{title}」推到 {target.Name} 失败");
            RunOnUi(() => StatusBanner = $"推到「{target.Name}」失败");
        }
    }

    /// <summary>播放模式在各端共用的名字（loop / shuffle / one / order）。</summary>
    public string PlaybackModeWire => MapModeToApi(PlaybackMode);

    private static string MapModeToApi(PlaybackMode mode) => mode switch
    {
        PlaybackMode.RepeatAll => "loop",
        PlaybackMode.Shuffle => "shuffle",
        PlaybackMode.RepeatOne => "one",
        _ => "order"
    };

    /// <summary>返回这首歌当前的有效收藏态（优先反映尚未落盘的乐观翻转与当前曲目状态）。</summary>
    public bool IsTrackFavorited(TrackItem track)
    {
        if (_pendingFavorites.TryGetValue(track.Id, out var pending)) return pending;
        if (CurrentTrack is { } cur && cur.Id == track.Id) return cur.IsFavorite;
        return RepositoryFavorited(track);
    }

    private bool RepositoryFavorited(TrackItem track) =>
        _repository is System.Reflection.DispatchProxy ? track.IsFavorite : _repository.IsTrackFavorited(track);

    private TrackItem SyncFavorite(TrackItem track)
    {
        if (string.IsNullOrEmpty(track.Id) || track.IsMissing) return track;
        var fav = _pendingFavorites.TryGetValue(track.Id, out var pending) ? pending : RepositoryFavorited(track);
        return track.IsFavorite == fav ? track : track with { IsFavorite = fav };
    }

    public async Task<string?> ToggleCurrentFavoriteAsync(CancellationToken ct = default)
    {
        var track = CurrentTrack;
        if (track is null) return "现在没有在放的歌";
        var step = await ToggleTrackFavoriteAsync(track, ct).ConfigureAwait(false);
        return step.Kind switch
        {
            FavoriteStepKind.Completed => null,
            FavoriteStepKind.NeedsRetry => step.Outcome?.Problems is { Length: > 0 } p ? $"收藏未完全同步。{p}" : step.Message,
            _ => step.Message
        };
    }

    /// <summary>按界面当前显示的状态执行收藏或取消收藏：即时翻心、失败回滚；单处直接移除，多处或旧服缺位置返回 NeedsChoice。</summary>
    public async Task<FavoriteStepResult> ToggleTrackFavoriteAsync(TrackItem track, CancellationToken ct = default)
    {
        if (FavoriteRules.BlockReason(track) is { } blocked) return new(FavoriteStepKind.Failed, track.IsFavorite, blocked);
        var repo = _repository;
        var session = repo.SessionKey;
        var wasFav = track.IsFavorite;
        _pendingFavorites[track.Id] = !wasFav;
        SyncFavoriteState(track.Id, !wasFav);
        void Settle(bool actual)
        {
            _pendingFavorites.TryRemove(track.Id, out _);
            if (ReferenceEquals(repo, _repository) && session == _repository.SessionKey) SyncFavoriteState(track.Id, actual);
        }
        if (!wasFav)
            return await SubmitFavoriteWriteAsync(track, true, expectedSession: session, rollbackTo: false, ct: ct).ConfigureAwait(false);

        FavoriteState state;
        try { state = await repo.GetFavoriteStateAsync(track, ct).ConfigureAwait(false); }
        catch (Exception ex)
        {
            Settle(true);
            var msg = ex is OperationCanceledException ? "收藏没改成，再试一次" : ex is InvalidOperationException ? ex.Message : "无法读取收藏位置，请稍后再试";
            return new(FavoriteStepKind.Failed, true, msg, SessionKey: session);
        }
        if (!ReferenceEquals(repo, _repository) || session != _repository.SessionKey)
        {
            _pendingFavorites.TryRemove(track.Id, out _);
            return new(FavoriteStepKind.Failed, true, "服务器已切换，请重新操作");
        }
        if (state.NeedsConfirm)
        {
            Settle(true);
            return new(FavoriteStepKind.NeedsChoice, true,
                state.HasLocations ? $"《{track.Title}》收藏在多个位置，请选择要移除的位置" : $"服务端未提供收藏位置，继续将移除《{track.Title}》的全部收藏",
                Choices: state.Locations, LegacyAll: !state.HasLocations, SessionKey: session);
        }
        if (!state.IsFavorite && state.Locations.Count == 0)
        {
            Settle(false);
            return new(FavoriteStepKind.Completed, false, $"已取消收藏《{track.Title}》", SessionKey: session);
        }
        var single = state.Locations[0];
        return await SubmitFavoriteWriteAsync(track, false, [single.Id], pickedName: single.Name, expectedSession: session, rollbackTo: true, ct: ct).ConfigureAwait(false);
    }

    /// <summary>提交一次指定或全量的收藏写入，支持会话核对与仅重试失败位置。</summary>
    public async Task<FavoriteStepResult> SubmitFavoriteWriteAsync(
        TrackItem track, bool desired, IReadOnlyList<string>? targets = null, bool legacyAll = false, string? pickedName = null,
        FavoriteWriteOutcome? previous = null, string? expectedSession = null, bool? rollbackTo = null, CancellationToken ct = default)
    {
        var repo = _repository;
        var session = expectedSession ?? repo.SessionKey;
        bool StillCurrent() => ReferenceEquals(repo, _repository) && session == _repository.SessionKey;
        void Finish(bool actual) { _pendingFavorites.TryRemove(track.Id, out _); if (StillCurrent()) SyncFavoriteState(track.Id, actual); }
        FavoriteStepResult Step(FavoriteStepKind kind, bool fav, string msg, FavoriteWriteOutcome? outc = null) =>
            new(kind, fav, msg, Outcome: outc ?? previous, Desired: desired, LegacyAll: legacyAll, PickedName: pickedName, SessionKey: session);
        FavoriteStepResult Fail(string msg) { if (rollbackTo.HasValue) Finish(rollbackTo.Value); return Step(FavoriteStepKind.Failed, rollbackTo ?? IsTrackFavorited(track), msg); }

        if (!StillCurrent()) { _pendingFavorites.TryRemove(track.Id, out _); return Step(FavoriteStepKind.Failed, IsTrackFavorited(track), "服务器已切换，请重新操作"); }
        FavoriteWriteOutcome outcome;
        try { outcome = await repo.WriteFavoriteAsync(track, desired, targets, session, ct).ConfigureAwait(false); }
        catch (OperationCanceledException) { return Fail("收藏没改成，再试一次"); }
        catch { return Fail("连不上服务器，收藏没改成"); }
        if (!StillCurrent()) { _pendingFavorites.TryRemove(track.Id, out _); return Step(FavoriteStepKind.Failed, IsTrackFavorited(track), "服务器已切换，请重新加载"); }

        var merged = previous is not null ? previous.WithRetry(outcome, targets ?? Array.Empty<string>()) : outcome;
        if (!merged.Confirmed || !string.IsNullOrEmpty(merged.Error)) return Fail(merged.Error ?? "收藏没改成，再试一次");
        Finish(merged.IsFavorite);
        return merged.Incomplete
            ? Step(FavoriteStepKind.NeedsRetry, merged.IsFavorite, $"《{track.Title}》的收藏没有全部完成", merged)
            : Step(FavoriteStepKind.Completed, merged.IsFavorite, FavoriteRules.FormatSuccess(track, desired, merged, pickedName), merged);
    }

    public void SyncFavoriteState(string trackId, bool favorite) => RunOnUi(() => ApplyFavorite(trackId, favorite));

    private void ApplyFavorite(string trackId, bool favorite)
    {
        if (CurrentTrack is { } cur && cur.Id == trackId && cur.IsFavorite != favorite)
            CurrentTrack = cur with { IsFavorite = favorite };
        for (var i = 0; i < _queue.Count; i++)
        {
            if (_queue[i].Id == trackId && _queue[i].IsFavorite != favorite)
                _queue[i] = _queue[i] with { IsFavorite = favorite };
        }
        FavoriteChanged?.Invoke(this, (trackId, favorite));
    }

    public async Task<ApiActionResult> AdjustLyricOffsetAsync(int deltaMs, CancellationToken ct = default)
    {
        var lyrics = CurrentLyrics;
        var track = CurrentTrack;
        if (lyrics is null || track is null || lyrics.TrackId != track.Id) return new(false, "暂无可校准的歌词");
        var nextOffset = Math.Clamp(lyrics.OffsetMs + deltaMs, -60000, 60000);
        RunOnUi(() =>
        {
            if (ReferenceEquals(CurrentLyrics, lyrics))
            {
                CurrentLyrics = lyrics with { OffsetMs = nextOffset };
                UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
            }
        });
        var offset = $"偏移 {nextOffset / 1000.0:+0.0;-0.0;0.0}s";
        if (!_repository.IsSandboxMode && (!long.TryParse(track.Id, out var id) || id <= 0))
        {
            if (_repository is not CoreMusicRepository core || track.Id.StartsWith("remote:", StringComparison.Ordinal))
                return new(true, $"{offset}，仅本次生效");
            try
            {
                core.SaveLocalOffset(track, nextOffset);
                return new(true, $"{offset}，已在本机记住");
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                return new(false, "本机保存失败，仅本次生效");
            }
        }
        try
        {
            await _repository.SaveLyricOffsetAsync(track.Id, nextOffset, ct).ConfigureAwait(false);
            return new(true, offset);
        }
        catch (InvalidOperationException) { return new(false, "偏移保存失败，仅本次生效"); }
    }

    /// <summary>用户手动切换歌词来源后，立即替换当前生效歌词并重新对齐高亮行。</summary>
    public void ReplaceCurrentLyrics(LyricDocument doc)
    {
        RunOnUi(() =>
        {
            if (CurrentTrack is null || CurrentTrack.Id != doc.TrackId) return;
            Interlocked.Increment(ref _lyricsLoadGeneration);
            CurrentLyrics = LocalLyrics(CurrentTrack, doc);
            UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
        });
    }

    /// <summary>
    /// 从底层音频时钟拉取快照并同步进度、Seek 300ms 确认/回退以及逐字歌词进度。
    /// 由 UI 帧周期或轻量调度器调用，不自行累加时间，杜绝漂移。
    /// </summary>
    public void SyncFromClock()
    {
        if (_disposed || (ViewingLocal ? _engineStopped : !_homeAllowed)) return;
        if (ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop)
        {
            if (_savedLocalPlaying && PendingLocalLoad is null && _savedLocalTrack is { } background)
            {
                var backgroundClock = _audioEngine.ReadClockSnapshot();
                if (!HandleSourceFailure(backgroundClock)) ObserveLocalStart(background, backgroundClock);
            }
            var elapsed = (_utcNowProvider() - _remoteSnapshotSyncedUtc).TotalSeconds;
            if (IsPlaying && !_isUserScrubbing && !_hasPendingSeek && elapsed >= 0 && elapsed < 3600)
            {
                var nextPos = _remoteSnapshotBaseSeconds + elapsed;
                if (DurationSeconds > 0.5) nextPos = Math.Min(nextPos, DurationSeconds);
                PositionSeconds = nextPos;
                OnPropertyChanged(nameof(DisplayedPositionSeconds));
            }
            // 还没读到过远端状态（刚推过去）也要去读，不然进度、歌词一直停着
            if (elapsed >= 6.0 && (_utcNowProvider() - _remoteRefreshAskedUtc).TotalSeconds >= 3.0)
            {
                _remoteRefreshAskedUtc = _utcNowProvider();
                _ = RefreshActiveRemoteSnapshotAsync(CancellationToken.None);
            }
            UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
            return;
        }

        if (PendingLocalLoad is not null) return;
        var snap = _audioEngine.ReadClockSnapshot();
        if (AcceptTransition() || HandleSourceFailure(snap)) return;
        if (!IsSwitchingTrack) ObserveCodec(snap.PlayedCodec);
        if (CurrentTrack is { } local) ObserveLocalStart(local, snap);
        ConsiderPreload(snap);
        BufferedSeconds = snap.BufferedSeconds;
        if (snap.DurationSeconds > 0.5)
        {
            DurationSeconds = snap.DurationSeconds;
        }

        if (_hasPendingSeek)
        {
            var elapsedMs = (_utcNowProvider() - _pendingSeekStartedUtc).TotalMilliseconds;
            var confirmedByGen = snap.SeekGeneration >= _expectedSeekGeneration;
            var confirmedByPos = Math.Abs(snap.PositionSeconds - _pendingSeekTargetSeconds) <= 0.35;

            if (confirmedByGen || confirmedByPos)
            {
                _hasPendingSeek = false;
                PositionSeconds = snap.PositionSeconds;
            }
            else if (elapsedMs >= SeekConfirmationTimeoutMs)
            {
                // 超过 300ms 底层仍未确认，按底层真实位置回退，不出现先跳回再跳走的鬼畜感
                _hasPendingSeek = false;
                PositionSeconds = snap.PositionSeconds;
            }
        }
        else if (!_isUserScrubbing)
        {
            PositionSeconds = snap.PositionSeconds;
            _ = ReportProgressAsync();
        }

        OnPropertyChanged(nameof(DisplayedPositionSeconds));
        UpdateLyricTracking(TimeSpan.FromSeconds(DisplayedPositionSeconds));
    }

    private void UpdateLyricTracking(TimeSpan position)
    {
        if (CurrentLyrics is null || CurrentLyrics.Lines.Count == 0)
        {
            ActiveLyricLineIndex = -1;
            ActiveLyricLineProgress = 0;
            return;
        }

        var idx = LrcParser.FindActiveLineIndex(CurrentLyrics, position);
        ActiveLyricLineIndex = idx;
        if (idx >= 0 && idx < CurrentLyrics.Lines.Count)
        {
            ActiveLyricLineProgress = LrcParser.ComputeLineProgress(
                CurrentLyrics.Lines[idx], position, CurrentLyrics.OffsetMs);
        }
        else
        {
            ActiveLyricLineProgress = 0;
        }
    }

    private bool LocalPlaying => ViewingLocal ? IsPlaying : _savedLocalPlaying;

    private async void OnAudioEngineTrackEnded(object? sender, EventArgs e)
    {
        try { await HandleLocalEndAsync().ConfigureAwait(false); }
        catch { /* 后台事件不能抛回播放器线程。 */ }
    }

    internal async Task HandleLocalEndAsync()
    {
        var generation = Volatile.Read(ref _playRequestGeneration);
        Task? advance = null;
        await RunOnUiAsync(() =>
        {
            AcceptTransition();
            var current = Volatile.Read(ref _playRequestGeneration);
            if (_disposed || !LocalPlaying ||
                (current == _adoptedGeneration ? _audioEngine.ReadClockSnapshot().IsPlaying != 0 : generation != current)) return;
            if ((ViewingLocal ? CurrentTrack : _savedLocalTrack) is { } song)
                ObserveLocalStart(song, _audioEngine.ReadClockSnapshot());
            if (PauseAtEnd)
            {
                CancelSleep();
                advance = PauseLocalForSleepAsync(true);
            }
            else advance = AdvanceLocalAsync(CancellationToken.None, isManual: false, endedGeneration: current);
        }).ConfigureAwait(false);
        if (advance != null) await advance.ConfigureAwait(false);
    }

    private sealed class LocalLoad(long generation)
    {
        public long Generation { get; } = generation;
        public TimeSpan? Seek;
    }

    private LocalLoad? _localLoad;
    private LocalLoad? PendingLocalLoad => Volatile.Read(ref _localLoad) is { } load &&
        load.Generation == Volatile.Read(ref _playRequestGeneration) ? load : null;

    private async Task FinishLocalLoadAsync(LocalLoad load, Func<bool> current, CancellationToken ct)
    {
        // 和切回本机、暂停、拖动在同一线程交接。定位期间又拖过就先用新位置。
        while (PendingLocalLoad == load && current())
        {
            Task? command = null;
            await RunOnUiAsync(() =>
            {
                if (PendingLocalLoad != load || !current()) return;
                if (load.Seek is { } position)
                {
                    load.Seek = null;
                    command = _audioEngine.SeekAsync(position, ct);
                    return;
                }
                _localLoad = null;
                command = !_mvHolds && (ViewingLocal ? IsPlaying : _savedLocalPlaying)
                    ? _audioEngine.PlayAsync(ct) : _audioEngine.PauseAsync(ct);
            }).ConfigureAwait(false);
            if (command is null) return;
            await command.ConfigureAwait(false);
        }
    }

    private async Task OpenLocalSelectionAsync(TrackItem track, AudioQuality quality, LocalLoad load, Task? silence, CancellationToken ct)
    {
        bool Current() => !_disposed && PendingLocalLoad == load;
        try
        {
            if (silence != null) await silence.ConfigureAwait(false);
            if (!Current()) return;
            await LoadLocalAudioAsync(track, quality, Current, ct).ConfigureAwait(false);
            await FinishLocalLoadAsync(load, Current, ct).ConfigureAwait(false);
        }
        finally { Interlocked.CompareExchange(ref _localLoad, null, load); }
    }

    public void Dispose()
    {
        if (_disposed) return;
        // 先与最后一次输出对齐，避免关闭后丢掉已实际开始、尚未刷新的记录。
        DiscardPrediction();
        if (!_engineStopped) _ = ReportProgressAsync(force: true);
        _disposed = true;
        ForgetSpeakerSleepView();
        CancelSeek();
        Interlocked.Increment(ref _playRequestGeneration);
        Interlocked.Increment(ref _lyricsLoadGeneration);
        Interlocked.Increment(ref _queueRequest);
        _remoteOperations.Cancel();
        _remoteOperations.Dispose();
        _clientQueue?.Dispose();
        CloseLibraryQueue();
        _savedLibraryQueue?.Dispose();
        _savedLibraryQueue = null;
        _audioEngine.TrackEnded -= OnAudioEngineTrackEnded;
        if (_apiClient is not null) _apiClient.LiveFlowReceived -= OnLiveFlowReceived;
    }
}
