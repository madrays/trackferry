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
    private bool _nonMusicBuiltinShown;

    private async Task RefreshNonMusicWordsAsync()
    {
        if (_services.IsSandboxMode)
        {
            NonMusicSummaryText.Text = "演示模式";
            return;
        }
        try
        {
            var state = await _services.ActiveRepository.GetNonMusicWordsAsync();
            if (state is null) return;
            _nonMusicState = state;
            RenderNonMusicWords();
        }
        catch { }
    }

    private void RenderNonMusicWords()
    {
        var palette = _services.ThemeManager.CurrentPalette;
        var custom = _nonMusicState?.Custom ?? Array.Empty<string>();
        var builtin = _nonMusicState?.Builtin ?? Array.Empty<string>();
        var max = _nonMusicState?.Max ?? 200;

        NonMusicSummaryText.Text = custom.Count > 0 ? $"已加 {custom.Count} 条" : $"内置 {builtin.Count} 条";
        NonMusicCustomHeaderText.Text = $"已添加（{custom.Count} / {max}）";
        NonMusicClearBtn.Visibility = custom.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        // 快捷词按钮
        NonMusicQuickStack.Children.Clear();
        var existingSet = new HashSet<string>(custom, StringComparer.OrdinalIgnoreCase);
        foreach (var word in NonMusicQuickSuggestions)
        {
            var w = word;
            var added = existingSet.Contains(w);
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

        // 已添加词条（每行 5 个，避免宽屏或窄屏溢出裁切）
        NonMusicCustomRows.Children.Clear();
        if (custom.Count == 0)
        {
            NonMusicCustomRows.Children.Add(new TextBlock
            {
                Text = "暂未添加自定义词条。遇到被误拦为点歌的儿歌、故事、戏曲或播客名称，加到这里即可放行给小爱原生处理。",
                FontSize = 12,
                Foreground = new SolidColorBrush(palette.Ink3),
                TextWrapping = TextWrapping.Wrap
            });
        }
        else
        {
            const int perRow = 5;
            for (var i = 0; i < custom.Count; i += perRow)
            {
                var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
                for (var j = i; j < Math.Min(i + perRow, custom.Count); j++)
                {
                    var word = custom[j];
                    var chip = new Border
                    {
                        CornerRadius = new CornerRadius(8),
                        Padding = new Thickness(9, 4, 5, 4),
                        Background = new SolidColorBrush(palette.Bg),
                        BorderBrush = new SolidColorBrush(palette.Line),
                        BorderThickness = new Thickness(1)
                    };
                    var chipInner = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
                    chipInner.Children.Add(new TextBlock
                    {
                        Text = word,
                        FontSize = 12,
                        Foreground = new SolidColorBrush(palette.Ink),
                        VerticalAlignment = VerticalAlignment.Center
                    });
                    var removeBtn = new Button
                    {
                        Content = "×",
                        FontSize = 12,
                        Padding = new Thickness(4, 0, 4, 0),
                        MinWidth = 0,
                        MinHeight = 0,
                        Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent),
                        BorderThickness = new Thickness(0),
                        Foreground = new SolidColorBrush(palette.Ink3),
                        IsEnabled = !_nonMusicSaving
                    };
                    removeBtn.Click += async (_, _) => await RemoveNonMusicWordAsync(word);
                    chipInner.Children.Add(removeBtn);
                    chip.Child = chipInner;
                    row.Children.Add(chip);
                }
                NonMusicCustomRows.Children.Add(row);
            }
        }

        NonMusicToggleBuiltinBtn.Content = _nonMusicBuiltinShown
            ? $"收起系统内置放行词（{builtin.Count} 条）"
            : $"查看系统内置放行词（{builtin.Count} 条）";
        NonMusicBuiltinText.Visibility = _nonMusicBuiltinShown ? Visibility.Visible : Visibility.Collapsed;
        NonMusicBuiltinText.Text = string.Join("、", builtin);
    }

    private async Task<bool> AddNonMusicWordsAsync(IEnumerable<string> words)
    {
        if (_nonMusicSaving) return false;
        var incoming = words.Select(w => w.Trim()).Where(w => w.Length > 0).ToList();
        if (incoming.Count == 0) return false;

        var tooLong = incoming.FirstOrDefault(w => w.EnumerateRunes().Count() > 32);
        if (tooLong is not null)
        {
            NotifyFeedback($"单个词条不能超过 32 个字：{tooLong[..Math.Min(16, tooLong.Length)]}…");
            return false;
        }

        var merged = new List<string>(_nonMusicState?.Custom ?? Array.Empty<string>());
        var seen = new HashSet<string>(merged, StringComparer.OrdinalIgnoreCase);
        var builtin = new HashSet<string>(_nonMusicState?.Builtin ?? Array.Empty<string>(), StringComparer.OrdinalIgnoreCase);
        var addedCount = 0;
        foreach (var w in incoming)
        {
            if (builtin.Contains(w)) continue;
            if (seen.Add(w))
            {
                merged.Add(w);
                addedCount++;
            }
        }
        if (addedCount == 0)
        {
            NotifyFeedback("输入的词条已在内置或自定义放行列表中");
            return true;
        }
        var beforeCount = _nonMusicState?.Custom.Count ?? 0;
        return await SaveNonMusicWordsListAsync(merged, saved =>
        {
            var actual = Math.Max(0, saved.Count - beforeCount);
            return actual > 0 ? $"已新增 {actual} 条非音乐放行词" : "放行词列表已保存";
        });
    }

    private async Task RemoveNonMusicWordAsync(string word)
    {
        if (_nonMusicSaving || _nonMusicState is null) return;
        var next = _nonMusicState.Custom.Where(w => !string.Equals(w, word, StringComparison.OrdinalIgnoreCase)).ToList();
        await SaveNonMusicWordsListAsync(next, _ => $"已移除放行词「{word}」");
    }

    private async Task<bool> SaveNonMusicWordsListAsync(List<string> next, Func<IReadOnlyList<string>, string> okToastFactory)
    {
        _nonMusicSaving = true;
        NonMusicAddBtn.IsEnabled = false;
        try
        {
            var (ok, state, err) = await _services.ActiveRepository.SaveNonMusicWordsAsync(next);
            if (!ok)
            {
                NotifyFeedback(string.IsNullOrWhiteSpace(err) ? "保存放行词失败" : err);
                return false;
            }
            if (state is not null) _nonMusicState = state;
            NotifyFeedback(okToastFactory(_nonMusicState?.Custom ?? Array.Empty<string>()));
            RenderNonMusicWords();
            return true;
        }
        finally
        {
            _nonMusicSaving = false;
            NonMusicAddBtn.IsEnabled = true;
        }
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
        var confirmed = await ConfirmAsync("清空自定义放行词", "清空所有自定义非音乐放行词？系统内置放行词不受影响。");
        if (!confirmed) return;
        await SaveNonMusicWordsListAsync(new List<string>(), _ => "已清空自定义非音乐放行词");
    }

    private void OnNonMusicToggleBuiltinClick(object sender, RoutedEventArgs e)
    {
        _nonMusicBuiltinShown = !_nonMusicBuiltinShown;
        RenderNonMusicWords();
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
        if (string.IsNullOrEmpty(text)) return;
        NonMusicTestResultText.Visibility = Visibility.Visible;
        NonMusicTestResultText.Text = "正在解析口令…";
        var res = await _services.ActiveRepository.ExplainIntentAsync(text);
        if (res is null)
        {
            NonMusicTestResultText.Text = "测试请求失败，请确认已连接到服务端。";
            return;
        }
        var palette = _services.ThemeManager.CurrentPalette;
        if (string.Equals(res.Why, "not_music", StringComparison.OrdinalIgnoreCase))
        {
            NonMusicTestResultText.Foreground = new SolidColorBrush(palette.Teal);
            NonMusicTestResultText.Text = string.IsNullOrWhiteSpace(res.Word)
                ? "放行给小爱原生处理（识别为非音乐内容）"
                : $"放行给小爱原生处理（命中放行词「{res.Word}」）";
        }
        else if (!string.IsNullOrWhiteSpace(res.Title))
        {
            NonMusicTestResultText.Foreground = new SolidColorBrush(palette.Stone);
            var target = string.IsNullOrWhiteSpace(res.Artist) ? res.Title : $"{res.Artist} - {res.Title}";
            NonMusicTestResultText.Text = $"TrackFerry 会接管点歌：{target}";
        }
        else
        {
            NonMusicTestResultText.Foreground = new SolidColorBrush(palette.Ink2);
            NonMusicTestResultText.Text = $"结果：{res.Why}";
        }
    }
}
