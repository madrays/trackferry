using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Controls;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

public sealed partial class ConsoleHubPage : Page
{
    private readonly AppServices _services = AppServices.Instance;
    private readonly SettingsAccess _access = AppServices.Instance.SettingsAccess;
    private readonly TrackFerry.CoreBridge.Data.ITrackFerryApiClient _owner = AppServices.Instance.ApiClient;
    private readonly SettingsCatalog _catalog;
    private bool _fromSettings;

    public ConsoleHubPage()
    {
        InitializeComponent();
        _catalog = new(_access, false, false, false);
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        var route = (e.Parameter as string ?? "more").Split(':', 2, StringSplitOptions.TrimEntries);
        if (route[0] is "" or "more") ShowMoreIndex();
        else
        {
            SelectTab(route[0], route.ElementAtOrDefault(1) == "settings");
            if (route is ["settings", var key] && HubFrame.Content is SettingsPage page) page.OpenCard(key);
        }
    }

    public void ShowMoreIndex()
    {
        if (!_services.CanUseHomeControl) { SelectTab("settings"); return; }
        if (HubFrame.Content is SettingsPage old) old.NavigationCacheMode = NavigationCacheMode.Disabled;
        HubFrame.Content = null;
        MoreIndexView.Visibility = Visibility.Visible;
        SubPageHost.Visibility = Visibility.Collapsed;
        AnnounceOrb.Active = true;
        MoreRows.Children.Clear();
        var shortcuts = new Dictionary<string, SettingRow>();
        foreach (var key in new[] { "settings", "local-cache", _access.Manage ? "speakers" : "alarms",
                     "say", "flow", "tv", "connection", "diagnostics", "partners", "about" })
        {
            var item = key == "settings" ? new Setting("settings", "设置", Hint: "搜索或浏览全部设置")
                : _catalog.Find(key)?.Item;
            if (item == null) continue;
            var row = new SettingRow();
            row.Bind(item, _ =>
            {
                if (key == "about")
                {
                    SelectTab("settings");
                    if (HubFrame.Content is SettingsPage settings) settings.OpenCard("about");
                }
                else SelectTab(key == "local-cache" ? "downloads" : key);
            });
            MoreRows.Children.Add(row);
            shortcuts.Add(key, row);
        }
        if (shortcuts.TryGetValue("connection", out var link)) link.Summary = _owner.IsSandbox ? "演示模式" : $"已连接 {_owner.BaseUrl}";
        if (_access.Manage) _ = RefreshSummariesAsync(shortcuts["speakers"], shortcuts["flow"]);
    }

    private async Task RefreshSummariesAsync(SettingRow devices, SettingRow flow)
    {
        var speakers = (await _owner.GetSpeakersAsync()).Where(s => s.InAccount).ToList();
        if (_owner != _services.ApiClient || !_services.CanSettings || MoreIndexView.Visibility != Visibility.Visible) return;
        var online = speakers.Count(s => string.Equals(s.Presence, "online", StringComparison.OrdinalIgnoreCase));
        devices.Summary = speakers.Count == 0 ? "未同步" : $"{online}/{speakers.Count} 在线";
        var flows = (await _owner.GetRecentFlowsAsync()).Items;
        if (_owner == _services.ApiClient && _services.CanSettings && flows.FirstOrDefault(f => !f.Cut && !f.Trial) is { } latest)
        {
            var source = latest.MatchedSource == "library" ? "曲库" : SourceNames.Of(latest.MatchedSource);
            flow.Summary = $"上次点歌「{latest.SpokenText}」 · {source} · {latest.TotalMs} ms";
        }
    }

    public void SelectTab(string tab, bool fromSettings = false)
    {
        var access = _services.SettingsAccess;
        if (tab == "speakers" && !access.Manage && access.Allows("alarms")) tab = "alarms";
        var key = tab.StartsWith("ai-", StringComparison.Ordinal) ? "ai" : tab;
        if (key != "downloads" && !access.Allows(key)) key = "settings";
        var pageType = key switch
        {
            "speakers" or "stereo" or "alarms" or "ai" => typeof(SpeakersPage),
            "tv" => typeof(TvCastPage),
            "flow" => typeof(FlowPage),
            "say" => typeof(SayPage),
            "downloads" => typeof(DownloadsPage),
            "connection" => typeof(ConnectionPage),
            "partners" => typeof(PartnersPage),
            "diagnostics" => typeof(DiagnosticsPage),
            _ => typeof(SettingsPage)
        };
        var title = pageType == typeof(SettingsPage) ? "设置" : _catalog.Find(key == "downloads" ? "local-cache" : key)!.Item.Title;

        _fromSettings = fromSettings && pageType != typeof(SettingsPage);
        if (!HubFrame.Navigate(pageType, title)) return;
        if (HubFrame.Content is SettingsPage page) page.Navigate = route => SelectTab(route, true);
        if (HubFrame.Content is SpeakersPage speakers) speakers.OpenSection(tab);
        HubFrame.BackStack.Clear();
        MoreIndexView.Visibility = Visibility.Collapsed;
        SubPageHost.Visibility = Visibility.Visible;
        AnnounceOrb.Active = false;
    }

    private void OnHubNavigated(object sender, NavigationEventArgs e)
    {
        ParentTitleText.Text = _fromSettings || _services.IsLocalPlayer && e.Content is not SettingsPage ? "设置" : _services.CanUseHomeControl ? "更多" : "首页";
        SubPageTitleText.Text = e.Parameter as string ?? "设置";
        ClaimLink.Visibility = e.Content is PartnersPage ? Visibility.Visible : Visibility.Collapsed;
        TrackFerry.CoreBridge.Diagnostics.DiagLog.I("页面", $"{ParentTitleText.Text} / {SubPageTitleText.Text}");
    }

    private void OnAnnounceClick(object sender, RoutedEventArgs e) => _services.MainWindow?.OpenAnnouncePanel();

    private void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (_fromSettings || _services.IsLocalPlayer && HubFrame.Content is not SettingsPage) SelectTab("settings");
        else if (!_services.CanUseHomeControl) _services.MainWindow?.NavigateToSection("home");
        else ShowMoreIndex();
    }

    internal bool FocusSettingsSearch() => HubFrame.Content is SettingsPage page && page.FocusSearch();

    internal void RefreshAccess()
    {
        // 即使模式没变，换连接或闹钟授权变化也不能保留旧子页和未保存的管理表单。
        if (_owner != _services.ApiClient || !_access.Matches(_services.CurrentMe))
            _services.MainWindow?.NavigateToSection("settings");
    }
}
