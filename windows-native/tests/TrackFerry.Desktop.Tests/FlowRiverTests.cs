using System.Numerics;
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
