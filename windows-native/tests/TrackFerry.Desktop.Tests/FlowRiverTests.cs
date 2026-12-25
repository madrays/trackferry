using System.Collections.ObjectModel;
using System.Numerics;
using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class FlowRiverTests
{
    private static CommandFlowRecord Flow(string source, FlowProgress? progress = null, string decision = "online", params FlowStageNode[] stages) =>
        new("1", "d1", "客厅音箱", "播放夜渡潮声", "", decision, source, "夜渡潮声", "林渡舟", "", 0, DateTimeOffset.UnixEpoch, stages, Progress: progress);

    private static FlowStageNode Asked(string key) => new(key, key, "done", 10, "", Asked: true);

    [Fact]
    public void Lanes_ShowEnabledAndAskedSourcesWithXiaomiLast()
    {
        Assert.Equal(new[] { "library", "kuwo", "kugou", "migu", "netease", "xiaomi" }, FlowLanes.For([], null));
        Assert.Equal(new[] { "library", "subsonic-a", "kugou", "xiaomi" }, FlowLanes.For(["subsonic-a"], Flow("kugou", null, "online", Asked("library"), Asked("kugou"))));
        Assert.Equal(new[] { "library", "kuwo", "link", "xiaomi" }, FlowLanes.For(["kuwo"], Flow("link")));
        Assert.Equal(new[] { "library", "kuwo", "xiaomi" }, FlowLanes.For(["kuwo"], Flow("", null, "native")));
    }

    private static CommandFlowRecord Heard(string id, string device, bool auto) => Flow("library") with { Id = id, DeviceId = device, Auto = auto };

    [Fact]
    public void Rows_FollowTheCasesSharedWithTheWeb()
    {
        var root = new DirectoryInfo(AppContext.BaseDirectory);
        while (!Directory.Exists(Path.Combine(root.FullName, "native-core"))) root = root.Parent!;
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(root.FullName, "native-core", "testdata", "flow_chains.json")));
        foreach (var one in doc.RootElement.GetProperty("cases").EnumerateArray())
        {
            List<CommandFlowRecord> Flows(string name) => one.GetProperty(name).EnumerateArray().Select(flow =>
                Heard(flow.GetProperty("id").GetString()!, flow.GetProperty("device").GetString()!, flow.TryGetProperty("auto", out _)) with
                {
                    ListName = flow.TryGetProperty("list", out var list) ? list.GetString()! : "", Cut = flow.TryGetProperty("cut", out _),
                    Timestamp = DateTimeOffset.FromUnixTimeSeconds(int.Parse(flow.GetProperty("id").GetString()![1..])),
                }).ToList();
            var flows = Flows("flows");
            var want = one.GetProperty("rows").EnumerateArray().Select(row => (Key: row.GetProperty("key").GetString()!, Chain: row.GetProperty("chain").GetBoolean(),
                Songs: row.GetProperty("flows").EnumerateArray().Select(id => id.GetString()!).ToArray())).ToList();
            Assert.Equal(want.Select(row => (row.Key, row.Chain)), FlowRow.Gather(flows).Select(row => (row.Key, row.Chain.Length > 0)));
            foreach (var row in want.Where(row => row.Chain))
                Assert.Equal(row.Songs, FlowRow.Gather(flows, row.Songs[^1]).Where(song => song.InChain).Select(song => song.Key));
            if (one.TryGetProperty("whole", out var whole))
                Assert.Equal(whole.EnumerateArray().Select(id => id.GetString()!), FlowRow.Gather(flows, one.GetProperty("opened").GetString(), older: Flows("older")).Where(song => song.InChain).Select(song => song.Key));
        }
    }

    [Fact]
    public void Rows_SayWhenAnOpenedChainGoesBackFurtherThanWasRead()
    {
        var older = Enumerable.Range(0, FlowRow.Older).Select(n => Heard($"run-{n}", "d1", true) with { Timestamp = DateTimeOffset.UnixEpoch.AddMinutes(-n) }).ToList();
        var rows = FlowRow.Gather(older.Take(3).ToList(), "run-0", older: older);
        Assert.Equal((FlowRow.Older + 1, true, 1), (rows.Count, rows[^1].More, rows.Count(row => row.More)));
        Assert.DoesNotContain(FlowRow.Gather(older.Take(3).ToList(), "run-0", older: older.SkipLast(1).ToList()), row => row.More);
        older[^1] = older[^1] with { Auto = false, Cut = true };
        Assert.DoesNotContain(FlowRow.Gather(older.Take(3).ToList(), "run-0", older: older), row => row.More);
    }

    [Fact]
    public void Rows_ThreeSpeakersPlayingOnKeepTheRequestInReach()
    {
        var history = new FlowHistory();
        history.Merge(Heard("5", "d0", false));
        for (var n = 1; n <= 300; n++)
            history.Merge(Heard($"run-{n}", $"d{n % 3}", true) with { Timestamp = DateTimeOffset.UnixEpoch.AddMinutes(n), ListName = n < 200 ? "歌单“夜航”" : "" });
        var rows = FlowRow.Gather(history.Items, selected: "run-150");
        Assert.Equal(["连播歌单“夜航”", "连播歌单“夜航”", "连播歌单“夜航”", ""], rows.Select(row => row.Chain));
        Assert.Equal("5", rows[^1].Flow.Id);
        Assert.Equal("d0", Assert.Single(rows, row => row.Selected).Flow.DeviceId);
        // 展开后每首都在，标记落到正在看的那首
        rows = FlowRow.Gather(history.Items, "run-300", "run-150");
        Assert.Equal((104, 100), (rows.Count, rows.Count(row => row.InChain)));
        Assert.Equal("run-150", Assert.Single(rows, row => row.Selected).Key);
    }

    private static CommandFlowRecord At(string id, string device, int seconds, bool open = false, bool auto = false) =>
        Heard(id, device, auto) with { Timestamp = DateTimeOffset.UnixEpoch.AddSeconds(seconds), Progress = new FlowProgress(Open: open, Pushed: !char.IsDigit(id[0])), Outcome = open ? "正在接管" : "已确认播放" };

    [Fact]
    public void History_AfterReconnectingFillsTheGapAndFinishesWhatWasUnderWay()
    {
        var history = new FlowHistory();
        foreach (var flow in new[] { At("run-1", "d1", 10, open: true), At("2", "d1", 20, open: true), At("live-3", "d2", 30, open: true), At("run-4", "d2", 40, open: true) }) history.Merge(flow);
        history.Interrupt();
        history.Merge(At("run-4", "d2", 40, open: true)); // 重连带来的，还在放
        IReadOnlyList<CommandFlowRecord> read = [At("run-5", "d1", 50), At("run-4", "d2", 40), At("run-3", "d2", 30), At("run-1", "d1", 10)];
        history.Reload(read);
        Assert.Equal(["run-5", "run-4", "run-3", "2", "run-1"], history.Items.Select(flow => flow.Id));
        Assert.Equal(["run-4", "2"], history.Items.Where(flow => flow.Progress!.Open).Select(flow => flow.Id)); // 口令这次没读到，先留着
        history.Reload([.. read, At("2", "d1", 20)]);
        Assert.Equal("run-4", Assert.Single(history.Items, flow => flow.Progress!.Open).Id);
    }

    [Fact]
    public void History_FailedReadAfterReconnectingLosesNothing()
    {
        var history = new FlowHistory();
        history.Merge(At("live-3", "d2", 30, open: true));
        history.Interrupt();
        history.Reload([]);
        Assert.Single(history.Items);
    }

    [Fact]
    public void History_NewsDoesNotDependOnBeingFirstInTheList()
    {
        var history = new FlowHistory();
        history.Merge(At("live-1", "d1", 100, open: true));
        Assert.True(history.IsNews(At("run-2", "d2", 98)));
        Assert.True(history.IsNews(At("run-2", "d2", 98), "d2"));
        Assert.False(history.IsNews(At("run-2", "d2", 98), "d1"));
        Assert.False(history.IsNews(At("live-1", "d1", 100)));
        Assert.False(history.IsNews(At("run-1", "d1", 101) with { Replaces = "live-1" }));
        Assert.False(history.IsNews(At("run-3", "d1", 102) with { Cut = true }));
        Assert.False(history.IsNews(At("live-0", "d1", 5)));
    }

    private sealed class Slot(string key) { public readonly string Key = key; }

    [Theory]
    [InlineData("a b c", "n a b c", "a b c")]
    [InlineData("a b c", "b c", "b c")]
    [InlineData("+d1 +d2 x", "+d2 +d1 x", "+d2 x")] // 另一台音箱换了歌，只动一行
    [InlineData("+d1 +d2 s1 s2 s3", "+d2 s0 s1 s2 s3 +d1", "+d2 s1 s2 s3")]
    [InlineData("+a a1 a2 a3 +b x", "+a +b b1 b2 x", "+a +b x")] // 收起一段，展开另一段
    [InlineData("a b c d e", "e x c a y", "")]
    [InlineData("", "a b", "")]
    [InlineData("a b", "", "")]
    public void Rows_KeepTheirObjectsWhenTheListChanges(string before, string after, string untouched)
    {
        var rows = new ObservableCollection<Slot>(before.Split(' ', StringSplitOptions.RemoveEmptyEntries).Select(key => new Slot(key)));
        var old = rows.ToDictionary(row => row.Key);
        var removed = new List<string>();
        rows.CollectionChanged += (_, e) => removed.AddRange(e.OldItems?.Cast<Slot>().Select(row => row.Key) ?? []);
        var next = after.Split(' ', StringSplitOptions.RemoveEmptyEntries).Select(key => new FlowRow(key, Flow("library"))).ToList();
        FlowRow.Arrange(rows, next, row => row.Key, row => new Slot(row.Key));
        Assert.Equal(next.Select(row => row.Key), rows.Select(row => row.Key));
        Assert.All(rows, row => Assert.True(!old.TryGetValue(row.Key, out var was) || ReferenceEquals(was, row)));
        Assert.DoesNotContain(removed, key => untouched.Split(' ').Contains(key));
    }

    [Fact]
    public void Rows_OpeningAnOldChainKeepsItWhenTheSpeakerHasAFullHistory()
    {
        var history = new FlowHistory();
        for (var n = 0; n < 500; n++) history.Merge(At($"run-{n}", "d1", n, auto: true) with { ListName = n < 5 ? "歌单“夜航”" : "歌单“潮声”" });
        var older = Enumerable.Range(1, 500).Select(n => At($"run-{500 - n}", "d1", 500 - n, auto: true) with { ListName = 500 - n < 5 ? "歌单“夜航”" : "歌单“潮声”" }).ToList();
        for (var n = 1; n < 40; n++) older.Add(At($"run-0{n}", "d1", -n, auto: true) with { ListName = "歌单“夜航”" });
        var rows = FlowRow.Gather(history.Items, "run-4", "run-4", older);
        Assert.Equal((500, 44), (history.Items.Count, rows.Count(row => row.InChain)));
        Assert.Equal("连播歌单“夜航”", Assert.Single(rows, row => row.Open).Chain);
    }

    [Theory]
    [InlineData(1200, 480)]
    [InlineData(500, 640)]
    public void Map_LinesJoinTheIconsWithoutGaps(float width, float height)
    {
        var map = new FlowMap(width, height, 6);
        for (var i = 0; i < 6; i++)
        {
            Assert.Equal(FlowMap.Port, Vector2.Distance(map.Into[i].End, map.Lanes[i]), 1f);
            Assert.Equal(FlowMap.Port, Vector2.Distance(map.Out[i].Start, map.Lanes[i]), 1f);
            Assert.True(Vector2.Distance(map.Out[i].End, i == 5 ? map.Speaker : map.Gate) < 1);
            Assert.InRange(map.Lanes[i].X, 0, width);
            Assert.InRange(map.Lanes[i].Y, 0, height);
        }
        Assert.True(Vector2.Distance(map.Hear.End, map.Mind) < 1);
        Assert.True(Vector2.Distance(map.Trunk.Start, map.Gate) < 1 && Vector2.Distance(map.Trunk.End, map.Speaker) < 1);
        // 光走得均匀：每一小段一样长
        var steps = Enumerable.Range(0, 20).Select(i => Vector2.Distance(map.Into[0].At(i / 20f), map.Into[0].At((i + 1) / 20f))).ToArray();
        Assert.True(steps.Max() - steps.Min() < map.Into[0].Length * .01f);
    }

    [Fact]
    public void Motion_LightsOneReachAfterAnotherAndWaitsForTheSpeaker()
    {
        var motion = new FlowMotion();
        var asking = Flow("", new FlowProgress(Decided: false, Open: true, HeardMs: 500));
        for (var i = 0; i < 100; i++) motion.Step(asking, .05f);
        Assert.Equal((1f, 0f), (motion.Hear, motion.Into));

        var taking = Flow("kugou", new FlowProgress(Taking: true, Open: true, LookupMs: 900));
        while (!motion.Step(taking, .016f))
        {
            Assert.True(motion.Out == 0 || motion.Into == 1);
            Assert.True(motion.Trunk == 0 || motion.Out == 1);
        }
        Assert.InRange(motion.Trunk, .5f, .95f);
        Assert.False(motion.Landed);
        Assert.True(motion.Step(Flow("kugou", new FlowProgress(Taking: true)), .016f)); // 接管失败
        Assert.Equal(0, motion.Trunk);

        var landed = Flow("kugou", new FlowProgress(Taking: true, Landed: true, TakeoverMs: 800));
        while (!motion.Step(landed, .016f)) { }
        Assert.True(motion.Landed);
    }

    [Fact]
    public void Motion_StopsHalfwayForATryAndNeverTakesOverForXiaomi()
    {
        var motion = new FlowMotion();
        Assert.True(motion.Step(Flow("kugou", new FlowProgress()), 60));
        Assert.Equal((.5f, 0f), (motion.Out, motion.Trunk));
        motion.Reset();
        Assert.True(motion.Step(Flow("xiaomi", new FlowProgress(), "native"), 60));
        Assert.Equal((1f, 0f), (motion.Out, motion.Trunk));
    }
}
