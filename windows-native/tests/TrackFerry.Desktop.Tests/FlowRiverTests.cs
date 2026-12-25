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
