using System.Drawing;
using System.Text.Json;
using System.Xml.Linq;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class ChartActionTests
{
    private static readonly string Desktop = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../../src/TrackFerry.Desktop"));
    private static readonly XNamespace X = "http://schemas.microsoft.com/winfx/2006/xaml";

    [Fact]
    public void TransparentPlaybackHostsAlwaysContainTheirOwnDisc()
    {
        foreach (var dir in new[] { "", "Pages", "Windows", "Controls" })
        foreach (var file in Directory.EnumerateFiles(Path.Combine(Desktop, dir), "*.xaml"))
        {
            var hosts = XDocument.Load(file).Descendants()
                .Where(node => (string?)node.Attribute("Style") == "{StaticResource TfPlayButtonStyle}");
            foreach (var host in hosts)
                Assert.Contains(host.Descendants(), element => element.Name.LocalName == "PlayOrb");
        }
    }

    [Fact]
    public void BothChartActionsHaveContrastingInkOnEveryButtonSurface()
    {
        var page = XDocument.Load(Path.Combine(Desktop, "Pages/ChartsPage.xaml"));
        var button = page.Descendants().Single(node => (string?)node.Attribute(X + "Name") == "FocusActionButton");
        var icons = button.Descendants().Where(node => node.Name.LocalName is "MorphIcon" or "FontIcon").ToArray();
        Assert.Equal(2, icons.Length);
        Assert.Equal("True", (string?)button.Attribute("UseSystemFocusVisuals"));
        var states = button.Descendants().Where(e => e.Attribute(X + "Key") != null)
            .ToDictionary(e => e.Attribute(X + "Key")!.Value);

        // 系统模板会替换底色。播放图标默认取按钮前景，搜索图标可以有自己的前景。
        using var tokens = JsonDocument.Parse(File.ReadAllText(Path.Combine(Desktop, "../../../design/tokens.json")));
        foreach (var preset in tokens.RootElement.GetProperty("themes").EnumerateObject())
        {
            var theme = preset.Value;
            Color Read(string name) => Color.FromArgb(Convert.ToInt32(theme.GetProperty(name).GetString()![1..], 16));
            var bg = Read("bg");
            Color Resolve(string? brush) => brush switch
            {
                "{ThemeResource TfStoneBrush}" => Read("stone"),
                "TfStoneHiBrush" => Read("stoneHi"),
                "{ThemeResource TfInkColor}" => Read("ink"),
                "{ThemeResource TfInk2Color}" => Read("ink2"),
                "{ThemeResource TfOnStoneBrush}" => theme.GetProperty("isDark").GetBoolean() ? bg : Color.White,
                _ => throw new InvalidOperationException($"未知画刷 {brush}")
            };

            var fills = new[] { Resolve((string?)button.Attribute("Background")),
                Resolve((string?)states["ButtonBackgroundPointerOver"].Attribute("ResourceKey")),
                Resolve((string?)states["ButtonBackgroundPressed"].Attribute("Color")),
                Resolve((string?)states["ButtonBackgroundDisabled"].Attribute("Color")) };
            foreach (var icon in icons)
            {
                var ink = Resolve((string?)(icon.Attribute("Foreground") ?? button.Attribute("Foreground")));
                foreach (var fill in fills)
                    Assert.True(Contrast(ink, fill, bg) >= 3, $"{preset.Name} {icon.Name.LocalName} {fill}");
            }
        }
    }

    private static double Contrast(Color ink, Color fill, Color page)
    {
        double Luminance(Color c)
        {
            double Linear(byte channel, byte under)
            {
                var x = (channel * c.A + under * (255 - c.A)) / (255.0 * 255);
                return x <= .04045 ? x / 12.92 : Math.Pow((x + .055) / 1.055, 2.4);
            }
            return .2126 * Linear(c.R, page.R) + .7152 * Linear(c.G, page.G) + .0722 * Linear(c.B, page.B);
        }
        var a = Luminance(ink);
        var b = Luminance(fill);
        return (Math.Max(a, b) + .05) / (Math.Min(a, b) + .05);
    }
}
