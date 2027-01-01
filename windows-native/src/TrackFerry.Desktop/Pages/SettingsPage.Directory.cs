using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using TrackFerry.Desktop.Controls;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

public sealed partial class SettingsPage
{
    private SettingsCatalog _catalog = null!;
    private readonly Dictionary<string, SettingRow> _rows = [];
    private readonly List<(string Title, StackPanel Section)> _sections = [];
    private readonly Dictionary<string, string> _suggestions = [];
    private bool _mvAvailable;
    private string? _pending;
    private double _offset;
    internal Action<string> Navigate { get; set; } = null!;

    private void BuildDirectory()
    {
        NavigationCacheMode = NavigationCacheMode.Required;
        var forms = SettingsList.Children.Cast<FrameworkElement>().ToDictionary(f => (string)f.Tag);
        SettingsList.Children.Clear();
        ServerQuality.Visibility = ServerAddress.Visibility = UpdateProxyPanel.Visibility =
            _access.Manage ? Visibility.Visible : Visibility.Collapsed;
        // 只为有权使用的表单建行。顺序与 MV 还要等服务器确认能力。
        _catalog = new(_access, order: true, mv: true, early: false);
        foreach (var (title, items) in _catalog.Groups)
        {
            var section = new StackPanel();
            var label = title.Length == 0 ? items[0].Title : title;
            _sections.Add((label, section));
            SettingsList.Children.Add(section);
            if (title.Length != 0)
                section.Children.Add(VoiceParts.Text(title, 13, "TfInk2Brush", bold: true));
            else Sections.Items.Add(new MenuFlyoutSeparator());
            var jump = new MenuFlyoutItem { Text = label };
            jump.Click += (_, _) => Locate(section, _rows[items[0].Key].Header);
            Sections.Items.Add(jump);
            foreach (var item in items)
            {
                var row = new SettingRow();
                row.Bind(item, _ => OpenCard(item.Key), forms);
                section.Children.Add(row);
                _rows.Add(item.Key, row);
            }
        }
        SectionPicker.Content = _sections[0].Title;
        if (_rows.TryGetValue("library-sources", out var library) && _services.LastLibraryKinds is { } active)
            library.Select(active.FirstOrDefault(k => k is not ("files" or "folder")) ?? "feiniu");
        UpdateDirectory();
    }

    private void UpdateDirectory(bool? mv = null)
    {
        if (mv.HasValue) _mvAvailable = mv.Value;
        _catalog = new(_access, _services.LastLibraryKinds is { Length: >= 2 }, _mvAvailable, _lastSnap?.UpdatePackaged == true);
        foreach (var key in new[] { "order", "mv" })
        {
            if (!_rows.TryGetValue(key, out var row)) continue;
            var visible = _catalog.Find(key) != null;
            if (!visible) row.Expand(false);
            row.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
        }
        if (!string.IsNullOrEmpty(Search.Text) && Search.IsSuggestionListOpen) Suggest();
    }

    private void Status(string key, string text)
    {
        if (_rows.TryGetValue(key, out var row)) row.Summary = text;
        else if (_catalog.Find(key) is { } target)
        {
            var parent = _rows[target.Row.Key];
            parent.SetStatus(key, text);
            if (key == "storage") parent.Summary = $"服务器 · {text}";
            if (key == "listen") parent.Summary = $"听歌识别 · {text}";
        }
    }

    private void OnSettingsViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        if (!Current || _sections.Count == 0) return;
        var bottom = SettingsScroll.ScrollableHeight > 0 && SettingsScroll.VerticalOffset >= SettingsScroll.ScrollableHeight - 1;
        var current = bottom ? _sections[^1] : _sections.LastOrDefault(s =>
            s.Section.TransformToVisual(SettingsList).TransformPoint(default).Y <= SettingsScroll.VerticalOffset + 20);
        SectionPicker.Content = current.Title ?? _sections[0].Title;
    }

    internal bool FocusSearch() => Current && Search.Focus(FocusState.Keyboard);

    private void OnSearchChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        if (args.Reason == AutoSuggestionBoxTextChangeReason.UserInput) Suggest();
    }

    private void Suggest()
    {
        _suggestions.Clear();
        foreach (var target in _catalog.Search(Search.Text))
        {
            var value = _rows[target.Row.Key].Status(target.Entry.Key);
            _suggestions[$"{target.Path} · {value}"] = target.Item.Key;
        }
        Search.ItemsSource = _suggestions.Keys.ToArray();
    }

    private void OnSearchSubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        var key = args.ChosenSuggestion is string chosen ? _suggestions.GetValueOrDefault(chosen)
            : _catalog.Search(args.QueryText).FirstOrDefault()?.Item.Key;
        if (key != null) OpenCard(key);
        else if (args.QueryText.Trim().Length != 0) NotifyFeedback("没有找到相关设置");
    }

    private void RestoreLocation()
    {
        if (_pending is { } key)
        {
            _pending = null;
            OpenCard(key);
        }
        else if (_offset > 0)
        {
            SettingsList.UpdateLayout();
            SettingsScroll.ChangeView(null, _offset, null, true);
        }
    }

    private void Locate(FrameworkElement anchor, Control control)
    {
        void Ready(object sender, RoutedEventArgs args)
        {
            anchor.Loaded -= Ready;
            Locate(anchor, control);
        }
        if (!anchor.IsLoaded) { anchor.Loaded += Ready; return; }
        DispatcherQueue.TryEnqueue(DispatcherQueuePriority.Low, () =>
        {
            if (!Current || !anchor.IsLoaded) return;
            SettingsList.UpdateLayout();
            if (anchor.ActualHeight <= 0) return;
            var y = anchor.TransformToVisual(SettingsList).TransformPoint(default).Y;
            // 先滚到位再给焦点。反过来，系统会为焦点再滚一次，把这一行停在播放条后面。
            SettingsScroll.ChangeView(null, Math.Max(0, y - 12), null, true);
            SettingsScroll.UpdateLayout();
            control.Focus(FocusState.Keyboard);
        });
    }

    internal void OpenCard(string key)
    {
        if (!IsLoaded) { _pending = key; return; }
        if (!Current || _catalog.Find(key) is not { } target) return;
        var id = target.Item.Key;
        var row = _rows[target.Row.Key];
        var window = _services.MainWindow;
        switch (target.Row.Key)
        {
            case "experience": _ = window?.OpenExperienceDialogAsync(); return;
            case "eq": window?.OpenEqualizerPanel(); return;
            case "timer": window?.OpenSleepTimerMenu(row.Header); return;
            case "announce": window?.OpenAnnouncePanel(); return;
            case "local-cache": Navigate("downloads"); return;
            case "speakers" or "stereo" or "alarms" or "ai" or "say" or "tv" or "flow":
                Navigate(id);
                return;
        }
        if (id == "partners") { Navigate(id); return; }
        row.Expand(true);
        row.Select(target.Entry.Key);
        if (id == "shortcuts") ShortcutPanel.IsExpanded = true;
        if (id == "community") Community.IsExpanded = true;
        if (id is "acquire-rules" or "acquire-quality") AcquireRules.IsExpanded = true;
        if (id == "password") PasswordEditor.IsExpanded = true;
        Control focus = id switch
        {
            "cast-format" => CastFormatCombo, "online-quality" => OnlineQualityCombo,
            "exclusive" => WasapiExclusiveSwitch, "gain" => ReplayGainCombo, "fade" => CrossfadeSlider,
            "preload-time" => PreloadProfileCombo, "hours" => AutoContinueDurationCombo,
            "bubbles" => Bubbles, "motion" => WaterStageSwitch, "away" => AwayBaseUrlBox,
            "acquire-rules" => AcquirePlaceCombo, "acquire-quality" => AcquireQualityCombo,
            "community" => Community, "mini" => MiniButton, "queue" => QueueButton,
            "shortcuts" => GlobalHotkeysCombo, "close" => CloseActionCombo, "sessions" => MyDevicesButton,
            "password" => CurPasswordBox, "family" => FamilyButton,
            "update-proxy" => UpdateProxyBox, "update" => CheckUpdateButton, "downloads" => DownloadLink,
            "logs" => LogLevelCombo, "sync" => SyncInterval,
            _ => row.Header
        };
        if (!focus.IsEnabled) focus = row.Header;
        Locate(focus == row.Header ? row : focus, focus);
    }

    private void OnMiniClick(object sender, RoutedEventArgs e) => _services.ToggleMiniPlayer();
    private void OnQueueClick(object sender, RoutedEventArgs e) => _services.OpenDetachedQueueWindow();
    private void OnConnectionClick(object sender, RoutedEventArgs e) => Navigate("connection");
}
