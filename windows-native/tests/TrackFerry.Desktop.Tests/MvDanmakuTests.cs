using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Mv;
using Xunit;

namespace TrackFerry.Desktop.Tests;

/// <summary>MV 横着看热评弹幕的排轨、换算、暂停、降级与开关/数据共用测试。</summary>
public sealed class MvDanmakuTests
{
    private static TrackComment Comment(string id, string content, int likes = 100) =>
        new(id, $"用户{id}", "网易云", content, likes, new DateTimeOffset(2024, 6, 1, 0, 0, 0, TimeSpan.Zero), true);

    private static TrackItem Song(string id = "101", string title = "雾里的灯塔", string artist = "林渡舟") =>
        new(id, title, "", artist, "", "专辑", TimeSpan.FromSeconds(90), "", 0, 0, 0, null, 0, 0, false, false, false, "曲库", "");

    [Theory]
    [InlineData(560, 3)]
    [InlineData(720, 3)]
    [InlineData(1080, 3)]
    [InlineData(559, 2)]
    [InlineData(480, 2)]
    [InlineData(360, 2)]
    public void LanesSwitchAt560Height(double height, int expectedLanes) =>
        Assert.Equal(expectedLanes, MvDanmakuEngine.ComputeLanes(height));

    [Theory]
    [InlineData(0, 56)]
    [InlineData(600, 56)]
    [InlineData(840, 56)]
    [InlineData(1200, 80)]
    [InlineData(1500, 100)]
    [InlineData(1920, 128)]
    [InlineData(2560, 128)]
    public void SpeedIsWidthOver15ClampedTo56And128(double width, double expectedSpeed) =>
        Assert.Equal(expectedSpeed, MvDanmakuEngine.ComputeSpeed(width), 3);

    [Fact]
    public void LayoutMetricsMatchSpecForNormalAndShortScreens()
    {
        var normalAwake = MvDanmakuEngine.ComputeLayout(1280, 720, controlsVisible: true);
        Assert.Equal(3, normalAwake.Lanes);
        Assert.Equal(34, normalAwake.RowHeight);
        Assert.Equal(42, normalAwake.RowStep);
        Assert.Equal(72, normalAwake.Top);
        Assert.Equal(72 + 42 * 2, normalAwake.LaneY(2));
        Assert.False(normalAwake.IsShort);
        Assert.Equal(26 * 14.5, normalAwake.MaxItemWidth, 3); // 377 < 1280 * 0.62

        var normalIdle = MvDanmakuEngine.ComputeLayout(1280, 720, controlsVisible: false);
        Assert.Equal(72, normalIdle.Top);

        var shortAwake = MvDanmakuEngine.ComputeLayout(500, 480, controlsVisible: true);
        Assert.Equal(2, shortAwake.Lanes);
        Assert.Equal(31, shortAwake.RowHeight);
        Assert.Equal(38, shortAwake.RowStep);
        Assert.Equal(62, shortAwake.Top);
        Assert.True(shortAwake.IsShort);
        Assert.Equal(500 * 0.62, shortAwake.MaxItemWidth, 3); // 310 < 26 * 13.5

        var shortIdle = MvDanmakuEngine.ComputeLayout(500, 480, controlsVisible: false);
        Assert.Equal(12, shortIdle.Top);
        Assert.Equal(12 + 38, shortIdle.LaneY(1));

        // 展开卡片水平位置夹在左右安全边距内
        Assert.Equal(22, MvDanmakuEngine.ComputeOpenCardX(-40, 1280, 360, isShort: false));
        Assert.Equal(1280 - 360 - 22, MvDanmakuEngine.ComputeOpenCardX(1200, 1280, 360, isShort: false));
        Assert.Equal(16, MvDanmakuEngine.ComputeOpenCardX(0, 500, 320, isShort: true));
    }

    [Theory]
    [InlineData(1280, 720, 3)]
    [InlineData(680, 420, 2)]
    public void LanesNeverOverlapAndAllRowsMoveAtSameSpeed(double width, double height, int expectedLanes)
    {
        var engine = new MvDanmakuEngine();
        var comments = Enumerable.Range(1, 12)
            .Select(i => Comment(i.ToString(), i % 3 == 0
                ? "那年我们在码头说好一起出发，后来只有我上了船，船开的时候一直没回头。"
                : $"第 {i} 条热评，窗外起雾了。"))
            .ToList();
        engine.SetComments(comments, serverEnabled: true);
        engine.SetViewport(width, height, controlsVisible: true);

        var expectedSpeed = MvDanmakuEngine.ComputeSpeed(width);
        var lastSpawnClock = double.NegativeInfinity;
        var seenLanes = new HashSet<int>();
        var totalSpawned = 0;

        for (var tick = 0; tick < 500; tick++) // 100 秒模拟，每拍 0.2 秒
        {
            var step = engine.Step(0.2);
            foreach (var item in step.Spawned)
            {
                totalSpawned++;
                seenLanes.Add(item.Lane);
                Assert.InRange(item.Lane, 0, expectedLanes - 1);
                Assert.Equal(expectedSpeed, item.Speed, 5);
                if (!double.IsNegativeInfinity(lastSpawnClock))
                {
                    Assert.True(item.SpawnedAt - lastSpawnClock >= MvDanmakuEngine.SpawnIntervalSeconds - 1e-6,
                        $"两条弹幕间隔过短：{item.SpawnedAt - lastSpawnClock:F3}s");
                }
                lastSpawnClock = item.SpawnedAt;
            }

            // 每一拍核对同一行里的所有在屏弹幕都不重叠且间距 >= 72px
            foreach (var group in engine.ActiveItems.GroupBy(x => x.Lane))
            {
                var ordered = group.OrderBy(x => x.SpawnedAt).ToList();
                for (var i = 1; i < ordered.Count; i++)
                {
                    var ahead = ordered[i - 1];
                    var behind = ordered[i];
                    Assert.Equal(ahead.Speed, behind.Speed, 5);
                    var aheadRight = engine.PositionX(ahead) + ahead.Width;
                    var behindLeft = engine.PositionX(behind);
                    Assert.True(behindLeft - aheadRight >= MvDanmakuEngine.LaneGap - 1e-6,
                        $"同行弹幕重叠或间距不足：lane={ahead.Lane}, gap={behindLeft - aheadRight:F2}");
                }
            }
        }

        Assert.True(totalSpawned >= 20);
        Assert.Equal(expectedLanes, seenLanes.Count);
    }

    [Fact]
    public void WideItemBlocksItsLaneUntilTailPlus72ClearsRightEdge()
    {
        var engine = new MvDanmakuEngine();
        engine.SetComments([Comment("1", "一条很长的热评"), Comment("2", "第二条")], serverEnabled: true);
        engine.SetViewport(600, 420, controlsVisible: true); // 速度 56px/s，2 行

        // 手动给每条固定 300px 宽，行 0 在 300+72=372px / 56 ≈ 6.64s 前不能再发
        var first = Assert.Single(engine.Step(0, (_, _) => 300).Spawned);
        Assert.Equal(0, first.Lane);

        // 3.2 秒后行 0 只走了 179.2px < 372px，必须排到行 1
        var second = Assert.Single(engine.Step(3.2, (_, _) => 300).Spawned);
        Assert.Equal(1, second.Lane);

        // 再过 3.2 秒（总 6.4s）：行 0 走了 358.4px < 372px，行 1 走了 179.2px < 372px，两行都被占，不能硬塞
        var blocked = engine.Step(3.2, (_, _) => 300);
        Assert.Empty(blocked.Spawned);

        // 再过 0.4 秒（总 6.8s）：行 0 走了 380.8px >= 372px，行 0 释放
        var third = Assert.Single(engine.Step(0.4, (_, _) => 300).Spawned);
        Assert.Equal(0, third.Lane);
        Assert.True(engine.PositionX(third) - (engine.PositionX(first) + first.Width) >= MvDanmakuEngine.LaneGap - 1e-6);
    }

    [Fact]
    public void PausingFreezesPositionsSpawningAndExpiryThenResumesSmoothly()
    {
        var engine = new MvDanmakuEngine();
        engine.SetComments([Comment("1", "第一条"), Comment("2", "第二条")], serverEnabled: true);
        engine.SetViewport(1200, 720, controlsVisible: true); // 80 px/s

        var first = Assert.Single(engine.Step(0, (_, _) => 200).Spawned);
        engine.Step(1.5);
        var xBefore = engine.PositionX(first);
        var remBefore = engine.RemainingSeconds(first);
        var clockBefore = engine.Clock;

        engine.SetPaused(true);
        for (var i = 0; i < 10; i++)
        {
            var frozen = engine.Step(5.0);
            Assert.Empty(frozen.Spawned);
            Assert.Empty(frozen.Expired);
        }

        Assert.Equal(clockBefore, engine.Clock, 6);
        Assert.Equal(xBefore, engine.PositionX(first), 6);
        Assert.Equal(remBefore, engine.RemainingSeconds(first), 6);
        Assert.Single(engine.ActiveItems);

        engine.SetPaused(false);
        engine.Step(0.5);
        Assert.Equal(xBefore - 0.5 * 80, engine.PositionX(first), 4);
    }

    [Fact]
    public void ReducedMotionFadesInPlaceFor7SecondsWithoutSameLaneOverlap()
    {
        var engine = new MvDanmakuEngine();
        engine.SetComments([Comment("1", "甲"), Comment("2", "乙"), Comment("3", "丙")], serverEnabled: true);
        engine.SetViewport(1000, 480, controlsVisible: true); // 2 行
        engine.SetReducedMotion(true);

        var a = Assert.Single(engine.Step(0, (_, _) => 200).Spawned);
        Assert.True(a.ReducedMotion);
        Assert.Equal(7.0, a.Duration, 3);
        var fixedX = engine.PositionX(a);
        Assert.Equal(0.0, engine.ReducedMotionOpacity(a), 3);

        engine.Step(0.7); // 10%
        Assert.Equal(fixedX, engine.PositionX(a), 6);
        Assert.Equal(1.0, engine.ReducedMotionOpacity(a), 3);

        // 3.2 秒后第二条进另一行，不覆盖行 0
        var b = Assert.Single(engine.Step(2.5, (_, _) => 200).Spawned);
        Assert.NotEqual(a.Lane, b.Lane);

        // 再过 3.2 秒（总 6.4s）：两行都还在 7 秒内，不能叠放第三条
        Assert.Empty(engine.Step(3.2, (_, _) => 200).Spawned);
        Assert.True(engine.ReducedMotionOpacity(a) < 1.0);

        // 到 7.0 秒，第一条淡出退场，行 0 腾出后新出第三条
        var step = engine.Step(0.6, (_, _) => 200);
        Assert.Contains(a.Key, step.Expired);
        var c = Assert.Single(step.Spawned);
        Assert.Equal(a.Lane, c.Lane);
    }

    [Fact]
    public void NoCommentsOrServerDisabledShowsNothing()
    {
        var engine = new MvDanmakuEngine();
        engine.SetViewport(1280, 720, controlsVisible: true);

        engine.SetComments([], serverEnabled: true);
        Assert.False(engine.ShouldDisplay);
        Assert.Empty(engine.Step(4.0).Spawned);

        engine.SetComments([Comment("1", "服务端关了也不该出")], serverEnabled: false);
        Assert.False(engine.ShouldDisplay);
        Assert.Empty(engine.Step(4.0).Spawned);

        // 从有热评切到无热评时清空在屏条目
        engine.SetComments([Comment("1", "有热评")], serverEnabled: true);
        Assert.True(engine.ShouldDisplay);
        Assert.Single(engine.Step(0).Spawned);

        engine.SetSnapshot(HotCommentsSnapshot.Empty("k", serverEnabled: true));
        Assert.False(engine.ShouldDisplay);
        Assert.Empty(engine.ActiveItems);
    }

    [Fact]
    public async Task SharedSwitchAndCacheWorkAcrossPlayerAndMv()
    {
        var store = new HotCommentsStore(initialEnabled: true);
        var playerSwitch = store.Enabled;
        var mvEngine = new MvDanmakuEngine();
        mvEngine.SetViewport(1280, 720, controlsVisible: true);
        mvEngine.SetSwitchEnabled(store.Enabled);

        store.EnabledChanged += on =>
        {
            playerSwitch = on;
            mvEngine.SetSwitchEnabled(on);
        };

        var longText = new string('风', 140);
        var repo = new FakeCommentsRepo(new CommentPage(
            "101", 1, 20, 128, false,
            [Comment("long", longText, 500), Comment("short", "前奏一响，夏天回来了", 32000)],
            Enabled: true));
        var track = Song();

        // 播放页和 MV 先后读取同一首歌：只请求一次仓库，短热评排在前面
        var fromPlayer = await store.LoadAsync(repo, track);
        var fromMv = await store.LoadAsync(repo, track);
        Assert.Equal(1, repo.Calls);
        Assert.Same(fromPlayer, fromMv);
        Assert.True(fromMv.HasComments);
        Assert.Equal("short", fromMv.Items[0].Id);
        Assert.Equal("long", fromMv.Items[1].Id);

        mvEngine.SetSnapshot(fromMv);
        Assert.Single(mvEngine.Step(0).Spawned);

        // 在任意一端关闭开关，另一端同步关闭并清空弹幕
        Assert.False(store.Toggle());
        Assert.False(playerSwitch);
        Assert.False(mvEngine.SwitchEnabled);
        Assert.False(mvEngine.ShouldDisplay);
        Assert.Empty(mvEngine.ActiveItems);

        // 再次打开后恢复显示
        Assert.True(store.Toggle());
        Assert.True(playerSwitch);
        Assert.True(mvEngine.ShouldDisplay);
        Assert.Single(mvEngine.Step(0).Spawned);

        // 服务端关闭热评时返回 HasComments=false，弹幕不显示
        store.ClearCache();
        Assert.True(store.Enabled); // 清缓存不改用户开关
        repo.NextPage = new CommentPage("101", 1, 20, 0, false, [], Enabled: false);
        var disabled = await store.LoadAsync(repo, track);
        Assert.False(disabled.ServerEnabled);
        Assert.False(disabled.HasComments);
        mvEngine.SetSnapshot(disabled);
        Assert.False(mvEngine.ShouldDisplay);
    }

    [Fact]
    public void ControlsVisibilityTogglePreservesActiveItemsWhileResizeResetsThem()
    {
        var engine = new MvDanmakuEngine();
        engine.SetComments([Comment("1", "一条热评")], serverEnabled: true);
        engine.SetViewport(600, 460, controlsVisible: true);
        Assert.Single(engine.Step(0).Spawned);

        // 仅收起控件（矮屏顶距 62 -> 12）保留在屏弹幕
        Assert.False(engine.SetViewport(600, 460, controlsVisible: false));
        Assert.Single(engine.ActiveItems);
        Assert.Equal(12, engine.Layout.Top);

        // 改变窗口宽高则重算路程并清空旧条目
        Assert.True(engine.SetViewport(1280, 720, controlsVisible: false));
        Assert.Empty(engine.ActiveItems);
    }

    [Fact]
    public void TextNormalizationAndLikesFormattingMatchSpec()
    {
        Assert.Equal("第一行 第二行 第三行", MvDanmakuEngine.SingleLineText("  第一行\n\n第二行\t  第三行 "));
        Assert.Equal("999", HotCommentsStore.FormatLikes(999));
        Assert.Equal("1,234", HotCommentsStore.FormatLikes(1234));
        Assert.Equal("3.2万", HotCommentsStore.FormatLikes(32000));
        Assert.Equal("13万", HotCommentsStore.FormatLikes(130000));
        Assert.Equal("1.2亿", HotCommentsStore.FormatLikes(120_000_000));
    }

    [Fact]
    public void HitTestFindsMovingAndPausedItemsAtExactBounds()
    {
        var engine = new MvDanmakuEngine();
        engine.SetComments([Comment("1", "命中测试")], serverEnabled: true);
        engine.SetViewport(1200, 720, controlsVisible: true); // 速度 80 px/s, top = 72, rowHeight = 34

        var item = Assert.Single(engine.Step(0, (_, _) => 200).Spawned);
        engine.Step(2.0); // left = 1200 - 160 = 1040, right = 1240, y in [72, 106]

        Assert.Equal(item.Key, engine.HitTest(1100, 88)?.Key);
        Assert.Null(engine.HitTest(900, 88));
        Assert.Null(engine.HitTest(1100, 200));

        // 帧内再走 0.5s：left = 1000
        Assert.Equal(item.Key, engine.HitTest(1010, 88, extraElapsedSeconds: 0.5)?.Key);

        // 暂停时额外时间不推进位置
        engine.SetPaused(true);
        Assert.Null(engine.HitTest(1010, 88, extraElapsedSeconds: 0.5));
        Assert.Equal(item.Key, engine.HitTest(1050, 88, extraElapsedSeconds: 0.5)?.Key);
    }

    private sealed class FakeCommentsRepo(CommentPage next) : IMusicRepository
    {
        public CommentPage NextPage { get; set; } = next;
        public int Calls { get; private set; }
        public bool IsSandboxMode => false;
        public FaultInjectionConfig FaultConfig => new();
        public void UpdateFaultConfig(FaultInjectionConfig config) { }
        public Task<IReadOnlyList<TrackItem>> GetLibraryTracksAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<TrackItem>> GetFavoriteTracksAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<AlbumItem>> GetAlbumsAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<AlbumItem?> GetAlbumAsync(string albumId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<TrackItem>> GetAlbumTracksAsync(string albumId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<ArtistItem>> GetArtistsAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<ArtistItem?> GetArtistAsync(string artistId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<TrackItem>> GetArtistTracksAsync(string artistId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<PlaylistItem>> GetPlaylistsAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<PlaylistItem?> GetPlaylistAsync(string playlistId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<TrackItem>> GetPlaylistTracksAsync(string playlistId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<PlaylistItem> CreatePlaylistAsync(string name, string description, CancellationToken ct = default) => throw new NotImplementedException();
        public Task AddTrackToPlaylistAsync(string playlistId, string trackId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task ReorderPlaylistTrackAsync(string playlistId, int oldIndex, int newIndex, CancellationToken ct = default) => throw new NotImplementedException();
        public Task SavePlaylistProgressAsync(string playlistId, string trackId, TimeSpan position, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<bool> ToggleFavoriteAsync(string trackId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<ChartItem>> GetChartsAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<SearchResultBundle> SearchAsync(string query, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<LyricDocument> GetLyricsAsync(string trackId, CancellationToken ct = default) => throw new NotImplementedException();
        public Task SaveLyricOffsetAsync(string trackId, int offsetMs, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<CommentPage> GetCommentsAsync(string trackId, int page = 1, int pageSize = 10, CancellationToken ct = default)
        {
            Calls++;
            return Task.FromResult(NextPage);
        }
        public Task<CommentPage> GetCommentsAsync(string trackId, string? title, string? artist, string tab = "hot", int offset = 0, CancellationToken ct = default)
        {
            Calls++;
            return Task.FromResult(NextPage);
        }
        public Task<IReadOnlyList<OutputTarget>> GetOutputTargetsAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task PushTrackToRemoteTargetAsync(string targetId, TrackItem track, TimeSpan position, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<string> ResolveStreamUriAsync(TrackItem track, AudioQuality quality, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<DownloadTaskItem>> GetDownloadTasksAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<DownloadTaskItem> EnqueueDownloadAsync(TrackItem track, AudioQuality quality, CancellationToken ct = default) => throw new NotImplementedException();
        public Task<CachePoolStatus> GetCachePoolStatusAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task UpdateCachePolicyAsync(long limitBytes, bool wifiOnlyLossless, CancellationToken ct = default) => throw new NotImplementedException();
        public Task ClearCachePoolAsync(CancellationToken ct = default) => throw new NotImplementedException();
        public Task<IReadOnlyList<DiscoveredServer>> DiscoverLanServersAsync(CancellationToken ct = default) => throw new NotImplementedException();
    }
}
