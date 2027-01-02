using System.Xml.Linq;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using TrackFerry.Desktop.Controls;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class PlaybackBadgeTests
{
    [Theory]
    [InlineData(220, 48, 120, true)]
    [InlineData(182, 48, 120, true)]
    [InlineData(181, 48, 120, false)]
    [InlineData(190, 172, 128, false)]
    [InlineData(190, 0, 128, false)]
    [InlineData(190, 172, 0, false)]
    public void WholeGroupsFitWithoutColliding(int room, int source, int spec, bool divide)
    {
        var sourceHeight = source == 0 ? 0 : 20;
        var specHeight = spec == 0 ? 0 : 16;
        var layout = PlaybackBadgeLayout.Fit(room, source, sourceHeight, 14, spec, specHeight);
        Assert.Equal(divide, layout.Divide);
        Assert.InRange(layout.Width, Math.Max(source, spec), room);
        Assert.True(layout.Width >= layout.SpecLeft + spec);
        Assert.True(layout.Height >= layout.SourceTop + sourceHeight);
        Assert.True(layout.Height >= layout.SpecTop + specHeight);
        if (divide)
        {
            Assert.True(layout.SpecLeft > source);
            Assert.Equal(layout.SourceTop + sourceHeight / 2, layout.SpecTop + specHeight / 2);
        }
        else
        {
            Assert.Equal(0, layout.SpecLeft);
            Assert.True(layout.SpecTop >= sourceHeight || spec == 0);
            if (spec == 0 || source == 0) Assert.Equal(Math.Max(sourceHeight, specHeight), layout.Height);
        }
    }

    [Theory]
    [InlineData("MainWindow")]
    [InlineData("Pages/DiscoverHomePage")]
    [InlineData("Pages/NowPlayingImmersivePage")]
    public void EachPlayerPresentsTheLiveSpecInAWrappingBadge(string page)
    {
        var root = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../../src/TrackFerry.Desktop"));
        var doc = XDocument.Load(Path.Combine(root, page + ".xaml"));
        var badge = Assert.Single(doc.Descendants(), node => node.Name.LocalName == "PlaybackBadge");
        var name = (string)badge.Attribute(XName.Get("Name", "http://schemas.microsoft.com/winfx/2006/xaml"))!;
        var code = CSharpSyntaxTree.ParseText(File.ReadAllText(Path.Combine(root, page + ".xaml.cs"))).GetRoot();
        var calls = code.DescendantNodes().OfType<InvocationExpressionSyntax>();
        Assert.Contains(calls, c => c.Expression is MemberAccessExpressionSyntax method &&
            method.Expression.ToString() == name && method.Name.Identifier.ValueText == "Show");
        var control = XDocument.Load(Path.Combine(root, "Controls/PlaybackBadge.xaml"));
        var labels = control.Descendants().Where(n => n.Name.LocalName == "TextBlock").ToList();
        Assert.Equal(2, labels.Count);
        foreach (var label in labels)
        {
            Assert.Equal("Wrap", (string?)label.Attribute("TextWrapping"));
            Assert.Null(label.Attribute("TextTrimming"));
            Assert.Null(label.Attribute("MaxLines"));
            Assert.Null(label.Attribute("MaxWidth"));
        }
    }
}

public sealed partial class PlaybackPreloadTests
{
    [Fact]
    public async Task PlayerKeepsUnitsUntilTheDecoderSelectsACompatibilityCopy()
    {
        using var api = new SettingsSafetyTests.LocalApi(path => path == "/api/tech" ? (200, """
            {"known":true,"format":"flac","label":"FLAC 24bit 192kHz","bits":24,"sample_rate":192000,"tier":"hires"}
            """) : (200, "{}"));
        using var scene = new Scene(api: api.Client);
        var ready = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        scene.Store.CurrentQualityChanged += (_, label) => { if (label != null) ready.TrySetResult(); };
        await scene.Store.PlayQueueAsync([First]);
        await ready.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal("FLAC 24/192", scene.Store.QualityFor(First));
        Assert.Equal("FLAC 24bit 192kHz", scene.Store.PlaybackSpecFor(First));
        scene.Audio.SelectedCodec = 1;
        scene.Tick(3);
        Assert.Equal("MP3", scene.Store.PlaybackSpecFor(First));
    }
}
