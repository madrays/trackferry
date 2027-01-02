using System.Text.Json;
using System.Xml.Linq;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Mv;
using TrackFerry.Desktop.Services;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class FeatureCatalogTests
{
    private static readonly string Desktop = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../../src/TrackFerry.Desktop"));
    private static readonly XNamespace X = "http://schemas.microsoft.com/winfx/2006/xaml";
    private static readonly JsonElement Data = JsonSerializer.Deserialize<JsonElement>(File.ReadAllText(Path.Combine(Desktop, "../../../design/features.json")));
    private static readonly Dictionary<string, JsonElement> Features = Data.GetProperty("features").EnumerateArray().ToDictionary(f => f.GetProperty("id").GetString()!);
    private static readonly Dictionary<string, string> Terms = new()
    {
        ["library"] = FeatureTerms.Library, ["local"] = FeatureTerms.Local, ["server"] = FeatureTerms.Server
    };

    private static void Check(string id, int count, string? title = null, string? oldTitle = null)
    {
        var feature = Features[id];
        var where = $"windows {feature.GetProperty("when")} {id}";
        var required = feature.GetProperty("required").EnumerateArray().Any(x => x.GetString() == "windows");
        var gap = feature.TryGetProperty("gap", out var gaps) && gaps.TryGetProperty("windows", out _);
        var term = feature.TryGetProperty("term", out var key) ? Terms[key.GetString()!] : null;
        Assert.False(gap && count > 0 && title == term, $"{where} 已补齐，请移入 required");
        var legacy = gap && oldTitle != null;
        var expected = required || legacy ? 1 : 0;
        Assert.True(expected == count, $"{where} 期望 {expected} 个入口，实际 {count} 个");
        if (count > 0) Assert.Equal(legacy ? oldTitle : term, title);
    }

    // 单测不启动 WinUI。按 XAML 的事件名找绑定，语法树只取对应方法里的命令和菜单项。
    private static XDocument Page(string file) => XDocument.Load(Path.Combine(Desktop, file + ".xaml"));
    private static XElement Named(XContainer page, string name) =>
        Assert.Single(page.Descendants(), e => (string?)e.Attribute(X + "Name") == name);
    private static MethodDeclarationSyntax Method(string file, string name) =>
        CSharpSyntaxTree.ParseText(File.ReadAllText(Path.Combine(Desktop, file + ".cs"))).GetRoot()
            .DescendantNodes().OfType<MethodDeclarationSyntax>().Single(m => m.Identifier.ValueText == name);
    private static IEnumerable<InvocationExpressionSyntax> Calls(SyntaxNode node, string method) =>
        node.DescendantNodes().OfType<InvocationExpressionSyntax>().Where(c => c.Expression.GetLastToken().ValueText == method);
    private static IEnumerable<string> Strings(SyntaxNode node) =>
        node.DescendantTokens().Where(t => t.IsKind(SyntaxKind.StringLiteralToken)).Select(t => t.ValueText);

    // 同一控件须同时有标题、Click 处理和加入可见列表的操作。
    private static IEnumerable<AssignmentExpressionSyntax> Clicks(SyntaxNode root) =>
        root.DescendantNodes().OfType<AssignmentExpressionSyntax>()
            .Where(a => a.IsKind(SyntaxKind.AddAssignmentExpression) && a.Left.GetLastToken().ValueText == "Click");

    private static string BoundTitle(SyntaxNode root, AssignmentExpressionSyntax click, string property)
    {
        var key = click.Left.GetFirstToken().ValueText;
        var item = root.DescendantNodes().OfType<VariableDeclaratorSyntax>().Single(v => v.Identifier.ValueText == key);
        var label = item.DescendantNodes().OfType<AssignmentExpressionSyntax>().Single(a => a.Left.ToString() == property);
        Assert.Single(Calls(root, "Add"), c => c.ArgumentList.Arguments is [{ Expression: IdentifierNameSyntax arg }] &&
            arg.Identifier.ValueText == key);
        return Strings(label.Right).Single();
    }

    [Fact]
    public void DirectorySearchAndLandingUseTheSameVisibleRows()
    {
        foreach (var (key, title) in Terms) Assert.Equal(Data.GetProperty("terms").GetProperty(key).GetString(), title);
        var settings = Features.Where(f => f.Value.GetProperty("surface").GetString() == "settings").Select(f => f.Key).ToArray();
        string[] actions = ["player.mv", "song.acquire", "song.download", "queue.download", "server.cache"];
        Assert.Equal(actions.Order(), Features.Keys.Except(settings).Order());
        var admin = new SettingsAccess(ClientMeInfo.DefaultAdmin, true, true, true, false);
        var member = admin with { Admin = false, Alarms = false, User = admin.User with
        {
            User = new(2, "member", "成员", "member"), Can = new(false, false, [], "none")
        }};
        var scenes = new Dictionary<string, SettingsAccess>
        {
            ["homeAdmin"] = admin, ["member"] = member, ["alarmMember"] = member with { Alarms = true },
            ["localPlayer"] = admin with { User = admin.User with { ExperienceMode = "local_player" } }
        };
        var forms = Named(Page("Pages/SettingsPage"), "SettingsList").Elements().ToArray();
        var open = Method("Pages/SettingsPage.Directory", "OpenCard");
        var routes = open.DescendantNodes().OfType<SwitchSectionSyntax>().ToArray();
        foreach (var (scene, access) in scenes)
        {
            var catalog = new SettingsCatalog(access, true, true, true);
            var rows = catalog.Groups.SelectMany(g => g.Rows).ToArray();
            foreach (var id in settings.Append("sources").Append("servers"))
            {
                var count = rows.Count(r => r.Key == id);
                if (scene == "homeAdmin" && id is not ("sources" or "servers")) Check(id, count);
                else
                {
                    var show = scene == "homeAdmin" || scene != "localPlayer" &&
                        (id == "announce" || scene == "alarmMember" && id == "alarms");
                    Assert.True(count == (show ? 1 : 0), $"windows {scene} {id} 实际 {count} 个入口");
                }
                var target = catalog.Find(id);
                if (count == 0)
                {
                    Assert.Null(target);
                    Assert.DoesNotContain(catalog.Search(id), t => t.Item.Key == id);
                    continue;
                }
                Assert.NotNull(target);
                Assert.Equal((id, id, id), (target.Row.Key, target.Entry.Key, target.Item.Key));
                Assert.Equal(target, catalog.Search(target.Item.Title).First());
                var route = routes.SingleOrDefault(s => s.Labels.Any(l => Strings(l).Contains(id)));
                if (id == "announce") Assert.Single(Calls(Assert.IsType<SwitchSectionSyntax>(route), "OpenAnnouncePanel"));
                else if (id == "alarms")
                {
                    var nav = Assert.Single(Calls(Assert.IsType<SwitchSectionSyntax>(route), "Navigate"));
                    Assert.Equal("id", nav.ArgumentList.Arguments.Single().Expression.ToString());
                    var hub = Method("Pages/ConsoleHubPage.xaml", "SelectTab");
                    var arm = hub.DescendantNodes().OfType<SwitchExpressionArmSyntax>().Single(a => Strings(a.Pattern).Contains(id));
                    Assert.Equal("typeof(SpeakersPage)", arm.Expression.ToString());
                    Assert.Single(Calls(hub, "OpenSection"));
                }
                else
                {
                    Assert.Null(route);
                    Assert.Single(forms, f => (string?)f.Attribute("Tag") == id);
                }
            }
        }
    }

    [Fact]
    public void CacheTitleBelongsToTheServerSwitch()
    {
        var forms = Named(Page("Pages/SettingsPage"), "SettingsList").Elements();
        var card = forms.Single(e => (string?)e.Attribute("Tag") == "sources");
        var toggle = Named(card, "KeepOnlineSongSwitch");
        var handler = Method("Pages/SettingsPage.xaml", toggle.Attribute("Toggled")!.Value);
        var title = toggle.Parent!.Descendants().First(e => e.Attribute("Text") != null).Attribute("Text")!.Value;
        Check("server.cache", Calls(handler, "SaveCacheSongsAsync").Count(), title, "听过的歌留一份");

        var servers = forms.Single(e => (string?)e.Attribute("Tag") == "servers");
        Named(servers, "SubsonicListStack");
        var render = Method("Pages/SettingsPage.xaml", "RenderSubsonicList");
        var keep = Clicks(render).Where(click => Calls(click, "UpdateSubsonicKeepAsync").Any(call =>
            call.ArgumentList.Arguments.Any(arg => arg.NameColon?.Name.Identifier.ValueText == "keep"))).ToArray();
        Check("server.cache", keep.Length, BoundTitle(render, Assert.Single(keep), "Content"), "听过的存到本机");
    }

    [Fact]
    public async Task CurrentTrackControlsThePlayerButtonAndOpensItsVideo()
    {
        const string file = "Pages/NowPlayingImmersivePage";
        var index = new MvIndex(_ => Task.FromResult(new MvListAnswer("demo", ["7"])));
        await index.RefreshAsync();
        Assert.True(index.Has("7"));
        Assert.False(index.Has("8"));
        var button = Named(Page(file), "ModeMvBtn");
        Assert.Equal("Button", button.Name.LocalName);
        var update = Method(file + ".xaml", "UpdateMvButton");
        var condition = update.DescendantNodes().OfType<ConditionalExpressionSyntax>().Single();
        var hasVideo = SyntaxFactory.ParseExpression("!_secondary && _services.MvTracks.Has(_services.PlaybackStore.CurrentTrack?.Id)");
        Assert.True(SyntaxFactory.AreEquivalent(hasVideo, condition.Condition), "windows withMv player.mv 只在主播放页且当前曲有 MV 时显示");
        Assert.Equal("Visibility.Visible", condition.WhenTrue.ToString());
        Assert.Equal("Visibility.Collapsed", condition.WhenFalse.ToString());
        Assert.Contains(update.DescendantNodes().OfType<AssignmentExpressionSyntax>(), a => a.Left.ToString() == "ModeMvBtn.Visibility");
        var click = Method(file + ".xaml", button.Attribute("Click")!.Value);
        Check("player.mv", Calls(click, "OpenMv").Count(c => c.ArgumentList.ToString() == "(track)"));
    }

    [Fact]
    public void SongAndQueueCommandsAreSeparate()
    {
        var table = Named(Page("Pages/SearchPage"), "OnlineResultsTable");
        var list = Named(Page("Pages/" + table.Name.LocalName), "TracksListView");
        var menu = Method("Pages/" + table.Name.LocalName + ".xaml", list.Attribute("RightTapped")!.Value);
        var handlers = Clicks(menu).ToArray();
        var downloads = handlers.Where(h => Calls(h, "DownloadSelectionAsync").Any()).ToArray();
        var download = Assert.Single(downloads);
        Assert.Equal("(selected)", Calls(download, "DownloadSelectionAsync").Single().ArgumentList.ToString());
        Check("song.download", downloads.Length, BoundTitle(menu, download, "Text"), "离线缓存");
        var acquire = handlers.Where(h => Calls(h, "AcquireTrackToLibraryAsync").Any()).ToArray();
        var single = Assert.Single(acquire);
        Assert.Equal("primary.Id", Calls(single, "AcquireTrackToLibraryAsync").Single().ArgumentList.Arguments.Last().Expression.ToString());
        Check("song.acquire", acquire.Length, BoundTitle(menu, single, "Text"));

        var queue = Page("MainWindow").Descendants().Single(e => (string?)e.Attribute("Click") == "OnQueueActions");
        Assert.Single(Calls(Method("MainWindow.xaml", queue.Attribute("Click")!.Value), "Open"), c => c.Expression.ToString() == "QueueActions.Open");
        var actions = Calls(Method("Controls/QueueActions", "Open"), "Add").Where(c => c.Expression is IdentifierNameSyntax).ToArray();
        Assert.NotEmpty(actions);
        var queueDownload = actions.Where(c => Calls(c, "ShowAsync").Any(call => call.Expression.ToString() == "DownloadDialog.ShowAsync")).ToArray();
        var command = Assert.Single(queueDownload);
        Assert.Single(Calls(command, "PlaylistQueueAsync"));
        Check("queue.download", queueDownload.Length, Strings(command.ArgumentList.Arguments.First()).Single());
    }
}
