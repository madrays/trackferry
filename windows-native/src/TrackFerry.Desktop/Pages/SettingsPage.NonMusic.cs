using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Pages;

public sealed partial class SettingsPage
{
    private static readonly string[] NonMusicQuickSuggestions =
    {
        "米小圈", "小猪佩奇", "凯叔", "汪汪队", "睡前故事", "郭德纲", "白噪音"
    };

    private NonMusicWordsState? _nonMusicState;
    private bool _nonMusicSaving;
    private int _nonMusicVersion;
    private int _nonMusicTestVersion;

    private async void OnRetryNonMusicClick(object sender, RoutedEventArgs e) => await RefreshNonMusicWordsAsync();

    private async Task RefreshNonMusicWordsAsync()
    {
        if (_nonMusicSaving || !CanAdmin) return;
        var version = ++_nonMusicVersion;
        _nonMusicState = null;
        ++_nonMusicTestVersion;
        NonMusicTestResultText.Visibility = Visibility.Collapsed;
        NonMusicExpander.IsEnabled = false;
        RetryNonMusicBtn.Visibility = Visibility.Collapsed;
        if (_services.IsSandboxMode)
        {
            Status("non-music", "演示模式");
            return;
        }
        Status("non-music", "正在读取…");
        NonMusicWordsState? state;
        try { state = await _services.ActiveRepository.GetNonMusicWordsAsync(); }
        catch (Exception) { state = null; }
        if (version != _nonMusicVersion || !CanAdmin) return;
        _nonMusicState = state;
        RenderNonMusicWords();
    }

    private void RenderNonMusicWords()
    {
        NonMusicExpander.IsEnabled = _nonMusicState is not null && !_nonMusicSaving;
        if (_nonMusicState is null)
        {
            Status("non-music", "读取失败");
            RetryNonMusicBtn.Visibility = Visibility.Visible;
            return;
        }
        var custom = _nonMusicState.Custom;
        var off = _nonMusicState.Off;
        Status("non-music", $"生效 {_nonMusicState.ActiveCount} 个");
        NonMusicBuiltinHeaderText.Text = off is { Count: > 0 } ? $"预设放行词（已关 {off.Count} 个）" : "预设放行词";
        NonMusicRestoreBtn.Visibility = off is null ? Visibility.Collapsed : Visibility.Visible;
        NonMusicLegacyText.Visibility = off is null ? Visibility.Visible : Visibility.Collapsed;
        NonMusicRestoreBtn.IsEnabled = off is { Count: > 0 };
        NonMusicCustomHeaderText.Text = $"自定义放行词（{custom.Count} / {_nonMusicState.Max}）";
        NonMusicClearBtn.Visibility = custom.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        // 快捷词按钮
        NonMusicQuickStack.Children.Clear();
        var existingSet = new HashSet<string>(custom, StringComparer.OrdinalIgnoreCase);
        foreach (var word in NonMusicQuickSuggestions)
        {
            var w = word;
            var added = existingSet.Contains(w) || (_nonMusicState.Builtin.Contains(w) && off?.Contains(w) != true);
            var btn = new Button
            {
                Content = added ? $"✓ {w}" : $"+ {w}",
                IsEnabled = !added && !_nonMusicSaving,
                FontSize = 11.5,
                Padding = new Thickness(9, 3, 9, 3),
                CornerRadius = new CornerRadius(8)
            };
            btn.Click += async (_, _) => await AddNonMusicWordsAsync(new[] { w });
            NonMusicQuickStack.Children.Add(btn);
        }

        RenderNonMusicRows(NonMusicBuiltinRows);
        RenderNonMusicRows(NonMusicCustomRows);
    }

    private void OnNonMusicRowsSizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (e.NewSize.Width != e.PreviousSize.Width) RenderNonMusicRows((StackPanel)sender);
    }

    private void RenderNonMusicRows(StackPanel host)
    {
        var state = _nonMusicState;
        if (state is null || host.ActualWidth <= 0) return;
        host.Children.Clear();
        var palette = _services.ThemeManager.CurrentPalette;
        var builtin = host == NonMusicBuiltinRows;
        var words = builtin ? state.Builtin : state.Custom;
        if (!builtin && words.Count == 0)
        {
            host.Children.Add(new TextBlock
            {
                Text = "还没有自定义词。想让小爱播放「米小圈上学记」，可以加上「米小圈」。",
                FontSize = 12,
                Foreground = new SolidColorBrush(palette.Ink3),
                TextWrapping = TextWrapping.Wrap
            });
            return;
        }

        StackPanel? row = null;
        double used = 0;
        foreach (var word in words)
        {
            var muted = builtin && state.Off?.Contains(word) == true;
            var readOnly = builtin && state.Off is null;
            var label = readOnly ? word : word + (muted ? "  +" : "  ×");
            var chip = new Button
            {
                Style = (Style)Application.Current.Resources["TfCompactButtonStyle"],
                Content = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center },
                VerticalContentAlignment = VerticalAlignment.Center,
                Foreground = new SolidColorBrush(muted ? palette.Ink3 : palette.Ink),
                Background = new SolidColorBrush(muted ? Microsoft.UI.Colors.Transparent : palette.Bg),
                MaxWidth = host.ActualWidth,
                MinWidth = 0,
                FontSize = 12,
                IsEnabled = !readOnly
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(chip, readOnly ? word : (muted ? "加回 " : "移除 ") + word);
            chip.Click += async (_, _) =>
            {
                if (!ReferenceEquals(state, _nonMusicState) || readOnly) return;
                var next = builtin
                    ? state with { Off = muted ? state.Off!.Where(w => w != word).ToList() : [.. state.Off!, word] }
                    : state with { Custom = state.Custom.Where(w => w != word).ToList() };
                await SaveNonMusicWordsListAsync(next, muted ? $"已加回「{word}」" : $"已移除「{word}」");
            };
            chip.Measure(new global::Windows.Foundation.Size(host.ActualWidth, double.PositiveInfinity));
            if (row is null || used + chip.DesiredSize.Width > host.ActualWidth)
            {
                row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = host.Spacing };
                host.Children.Add(row);
                used = 0;
            }
            row.Children.Add(chip);
            used += chip.DesiredSize.Width + row.Spacing;
        }
    }

    private async Task<bool> AddNonMusicWordsAsync(IEnumerable<string> words)
    {
        if (_nonMusicSaving || _nonMusicState is null) return false;
        var incoming = words.Select(w => w.Trim()).Where(w => w.Length > 0).ToList();
        if (incoming.Count == 0) return false;

        var tooLong = incoming.FirstOrDefault(w => w.EnumerateRunes().Count() > 32);
        if (tooLong is not null)
        {
            NotifyFeedback($"单个词条不能超过 32 个字：{tooLong[..Math.Min(16, tooLong.Length)]}…");
            return false;
        }

        var merged = NonMusicWordsState.Merge(_nonMusicState, incoming);
        if (merged is null) return false;
        var added = merged.ActiveCount - _nonMusicState.ActiveCount;
        if (added == 0)
        {
            NotifyFeedback("已在放行列表中");
            return true;
        }
        return await SaveNonMusicWordsListAsync(merged, $"已加入 {added} 个放行词");
    }

    private async Task<bool> SaveNonMusicWordsListAsync(NonMusicWordsState next, string tip)
    {
        if (_nonMusicSaving || _nonMusicState is null || !CanAdmin) return false;
        var version = ++_nonMusicVersion;
        var retry = NonMusicTestResultText.Visibility == Visibility.Visible;
        ++_nonMusicTestVersion;
        NonMusicTestResultText.Visibility = Visibility.Collapsed;
        _nonMusicSaving = true;
        NonMusicExpander.IsEnabled = false;
        try
        {
            var (ok, state, err) = await _services.ActiveRepository.SaveNonMusicWordsAsync(next.Custom, next.Off);
            if (version != _nonMusicVersion || !CanAdmin) return false;
            if (!ok || state is null)
            {
                NotifyFeedback(string.IsNullOrWhiteSpace(err) ? "保存放行词失败" : err);
                return false;
            }
            _nonMusicState = state;
            NotifyFeedback(tip);
        }
        finally
        {
            _nonMusicSaving = false;
            if (version == _nonMusicVersion && CanAdmin) RenderNonMusicWords();
        }
        if (retry) await RunNonMusicTestAsync();
        return true;
    }

    private static IEnumerable<string> SplitNonMusicInput(string raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return Array.Empty<string>();
        return raw.Split(new[] { ',', '，', '、', ';', '；', '\n', '\r', '\t' }, StringSplitOptions.RemoveEmptyEntries)
            .Select(s => s.Trim())
            .Where(s => s.Length > 0);
    }

    private async void OnNonMusicAddClick(object sender, RoutedEventArgs e)
    {
        var words = SplitNonMusicInput(NonMusicInputBox.Text).ToList();
        if (words.Count == 0) return;
        if (await AddNonMusicWordsAsync(words))
            NonMusicInputBox.Text = string.Empty;
    }

    private async void OnNonMusicInputKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != global::Windows.System.VirtualKey.Enter) return;
        e.Handled = true;
        var words = SplitNonMusicInput(NonMusicInputBox.Text).ToList();
        if (words.Count == 0) return;
        if (await AddNonMusicWordsAsync(words))
            NonMusicInputBox.Text = string.Empty;
    }

    private async void OnNonMusicClearClick(object sender, RoutedEventArgs e)
    {
        if (_nonMusicSaving || _nonMusicState is null || _nonMusicState.Custom.Count == 0) return;
        var original = _nonMusicState;
        var confirmed = await ConfirmAsync("清空自定义放行词", "清空所有自定义非音乐放行词？系统内置放行词不受影响。");
        if (!confirmed || !ReferenceEquals(original, _nonMusicState)) return;
        await SaveNonMusicWordsListAsync(original with { Custom = [] }, "已清空自定义放行词");
    }

    private async void OnNonMusicRestoreClick(object sender, RoutedEventArgs e)
    {
        if (_nonMusicState?.Off is { Count: > 0 })
            await SaveNonMusicWordsListAsync(_nonMusicState with { Off = [] }, "已恢复全部预设");
    }

    private void OnNonMusicTestChanged(object sender, TextChangedEventArgs e)
    {
        ++_nonMusicTestVersion;
        NonMusicTestResultText.Visibility = Visibility.Collapsed;
    }

    private async void OnNonMusicTestClick(object sender, RoutedEventArgs e) => await RunNonMusicTestAsync();

    private async void OnNonMusicTestKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != global::Windows.System.VirtualKey.Enter) return;
        e.Handled = true;
        await RunNonMusicTestAsync();
    }

    private async Task RunNonMusicTestAsync()
    {
        var text = NonMusicTestBox.Text?.Trim() ?? string.Empty;
        if (_nonMusicSaving || !CanAdmin || string.IsNullOrEmpty(text)) return;
        var version = ++_nonMusicTestVersion;
        var settingsVersion = _nonMusicVersion;
        NonMusicTestResultText.Visibility = Visibility.Visible;
        NonMusicTestResultText.Text = "正在解析口令…";
        var res = await _services.ActiveRepository.ExplainIntentAsync(text);
        if (version != _nonMusicTestVersion || settingsVersion != _nonMusicVersion || !CanAdmin) return;
        if (res is null)
        {
            NonMusicTestResultText.Text = "测试请求失败，请确认已连接到服务端。";
            return;
        }
        var palette = _services.ThemeManager.CurrentPalette;
        NonMusicTestResultText.Foreground = new SolidColorBrush(res.Why == "not_music" ? palette.Teal : palette.Ink2);
        NonMusicTestResultText.Text = res.Why switch
        {
            "not_music" => string.IsNullOrWhiteSpace(res.Word) ? "交给小爱" : $"含有「{res.Word}」，交给小爱",
            "no_verb" or "empty" => "没有听到点歌的开头，交给小爱",
            "control" => "这是播放控制口令",
            _ => "没有放行，TrackFerry 会按点歌口令处理"
        };
    }
}
