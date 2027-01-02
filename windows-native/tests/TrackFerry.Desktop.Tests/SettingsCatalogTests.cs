using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public class SettingsCatalogTests
{
    private static readonly ClientMeInfo Admin = ClientMeInfo.DefaultAdmin with { CanChangeMode = true };
    private static readonly SettingsAccess Full = new(Admin, true, true, true, false);
    private static readonly SettingsAccess Member = new(Admin with
    {
        User = new(9, "private_login", "private_display", "member"),
        Can = new(false, false, [], "none"), NetworkAwayUrl = "https://private_host"
    }, true, false, false, false);

    [Fact]
    public void MenuAndTargetsFollowTheSameOrderWithAboutAtTheEnd()
    {
        var catalog = new SettingsCatalog(Full, true, true, true);
        Assert.Equal(new[]
        {
            "library-sources folder folders-view sync order lists mv",
            "experience quality output eq preload local-cache playing timer lyrics desktop-lyrics",
            "xiaomi address speakers stereo alarms speaker-voice ai say flow announce",
            "sources members servers acquire comments",
            "connection me appearance account-family brand tv automation-push ops-storage", "about"
        }, catalog.Groups.Select(g => string.Join(" ", g.Rows.Select(r => r.Key))));
        Assert.Empty(catalog.Groups[^1].Title);
        Assert.NotEmpty(new Setting("settings", "设置").IconPath());
        foreach (var key in new[] { "diagnostics", "partners" }) Assert.NotEmpty(catalog.Find(key)!.Item.IconPath());
        var rows = catalog.Groups.SelectMany(g => g.Rows).ToArray();
        Assert.Equal(rows.Length, rows.Select(r => r.IconPath()).Distinct().Count());
        foreach (var row in rows)
        {
            Assert.NotEmpty(row.IconPath());
            Assert.NotEmpty(row.Hint);
            Assert.Equal(row.Key, catalog.Find(row.Key)?.Row.Key);
            foreach (var entry in row.Tabs ?? [row])
            {
                Assert.Equal(entry.Key, catalog.Find(entry.Key)?.Entry.Key);
                foreach (var field in entry.Fields ?? [])
                {
                    var target = Assert.IsType<SettingTarget>(catalog.Find(field.Key));
                    Assert.Equal((row.Key, entry.Key, field.Key), (target.Row.Key, target.Entry.Key, target.Item.Key));
                }
            }
        }
    }

    [Theory]
    [InlineData("更多曲库", "library-sources")]
    [InlineData("飞牛", "feiniu")]
    [InlineData("自动扫描频率", "sync")]
    [InlineData("音质与音效", "quality")]
    [InlineData("播放   ｗａｓａｐｉ", "exclusive")]
    [InlineData("ReplayGain", "gain")]
    [InlineData("网络状况", "preload-time")]
    [InlineData("离线下载与缓存", "local-cache")]
    [InlineData("单曲播完", "playing")]
    [InlineData("播完这首", "timer")]
    [InlineData("播放页动态效果", "motion")]
    [InlineData("音箱与闹钟", "speakers")]
    [InlineData("non_music", "non-music")]
    [InlineData("AI 点歌", "ai-music")]
    [InlineData("实时点歌流转", "flow")]
    [InlineData("Subsonic 服务器", "servers")]
    [InlineData("在外面也想听", "away")]
    [InlineData("外观与窗口", "appearance")]
    [InlineData("转存音质", "acquire-quality")]
    [InlineData("微信群", "community")]
    [InlineData("全局快捷键", "shortcuts")]
    [InlineData("管理密码", "password")]
    [InlineData("闹钟授权", "family")]
    [InlineData("联动与推送 WebHook", "hooks")]
    [InlineData("本机诊断日志", "diagnostics")]
    [InlineData("日志与诊断", "logs")]
    [InlineData("update‑proxy", "update-proxy")]
    public void LegacySearchOpensTheMatchingEntry(string query, string expected)
    {
        var catalog = new SettingsCatalog(Full, true, true, true);
        var result = catalog.Search(query).First();
        Assert.Equal(expected, result.Item.Key);
        Assert.Equal(result, catalog.Find(expected));
        Assert.Contains(result.Row.Title, result.Path);
    }

    [Fact]
    public void MemberCannotFindOrOpenManagementTargetsOrSearchPersonalValues()
    {
        var catalog = new SettingsCatalog(Member, true, true, true);
        foreach (var key in new[] { "小米账号", "备份", "更新代理", "服务端更新", "家庭成员", "address", "away", "logs",
                     "cast-format", "playing", "alarms", "private_login", "private_display", "private_host" })
        {
            Assert.Empty(catalog.Search(key));
            Assert.Null(catalog.Find(key));
        }
        Assert.Null(catalog.Find("family"));
        Assert.Equal("password", catalog.Find("account-family")?.Item.Key);
        Assert.Equal("password", catalog.Find("sessions")?.Row.Key);
        Assert.Equal("diagnostics", catalog.Find("diagnostics")?.Row.Key);
        Assert.Equal("members", Assert.Single(catalog.Search("VIP")).Item.Key);
        var granted = new SettingsCatalog(Member with { Alarms = true }, false, false, false);
        Assert.Equal("alarms", Assert.Single(granted.Search("音乐闹钟")).Item.Key);
        Assert.Null(granted.Find("speakers"));
    }

    [Fact]
    public void LocalPlayerHasNoEmptyOrHomeOnlyGroupEvenForAdmin()
    {
        var local = new SettingsCatalog(Full with { User = Admin with { ExperienceMode = "local_player" } }, true, true, true);
        Assert.Equal(new[] { "experience", "quality", "output", "eq", "preload", "local-cache", "timer",
            "lyrics", "desktop-lyrics", "members", "me", "appearance", "password", "about" },
            local.Groups.SelectMany(g => g.Rows).Select(r => r.Key));
        Assert.All(local.Groups, group => Assert.NotEmpty(group.Rows));
        Assert.Empty(local.Search("闹钟"));
        Assert.Empty(local.Search("诊断"));
        Assert.Null(local.Find("update-proxy"));
        Assert.NotNull(local.Find("sessions"));
        Assert.NotNull(local.Find("shortcuts"));
    }

    [Fact]
    public void AbsentServerCapabilitiesDoNotCreateHits()
    {
        var old = new SettingsCatalog(Full with { User = ClientMeInfo.DefaultAdmin }, false, false, false);
        foreach (var key in new[] { "mv", "order", "experience", "抢先更新", "成员播放权限" })
            Assert.Empty(old.Search(key));
        Assert.Equal("non-music", old.Find("non_music")?.Item.Key);
        Assert.Equal("speaker-voice", old.Find("speaker-voice")?.Row.Key);
        Assert.Equal("playing", old.Find("playing")?.Row.Key);
        Assert.Empty(old.Search(" _ - "));
    }
}
