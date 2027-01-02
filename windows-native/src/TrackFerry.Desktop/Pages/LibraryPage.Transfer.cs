using System.IO;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Controls;
using TrackFerry.Desktop.Services;
using Windows.Storage.Pickers;
using WinRT.Interop;

namespace TrackFerry.Desktop.Pages;

public sealed partial class LibraryPage
{
    private bool _transferDialogOpen;

    private async void OnImportPlaylistClick(object sender, RoutedEventArgs e)
    {
        if (_transferDialogOpen) return;
        if (_services.IsSandboxMode)
        {
            _services.MainWindow?.ShowToast("演示模式不支持导入歌单");
            return;
        }
        _transferDialogOpen = true;
        try
        {
            await ShowImportPlaylistDialogAsync();
        }
        finally
        {
            _transferDialogOpen = false;
        }
    }

    private async void OnExportFavoritesClick(object sender, RoutedEventArgs e)
    {
        await ExportPlaylistWithPickerAsync(this, "favorites", "我的收藏");
    }

    internal static async Task ExportPlaylistWithPickerAsync(Page host, string guid, string displayName)
    {
        var services = AppServices.Instance;
        if (services.IsSandboxMode)
        {
            services.MainWindow?.ShowToast("演示模式不支持导出歌单");
            return;
        }
        var palette = services.ThemeManager.CurrentPalette;
        var panel = new StackPanel { Spacing = 10, MinWidth = 360 };
        panel.Children.Add(new TextBlock
        {
            Text = $"选择「{displayName}」的导出格式（自动脱敏，不包含任何账号凭据与内网路径）：",
            FontSize = 12.5,
            Foreground = new SolidColorBrush(palette.Ink2),
            TextWrapping = TextWrapping.Wrap
        });
        var formatCombo = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch, SelectedIndex = 0 };
        formatCombo.Items.Add(new ComboBoxItem { Content = "M3U8 通用歌单（.m3u8 · 兼容主流播放器）", Tag = "m3u8" });
        formatCombo.Items.Add(new ComboBoxItem { Content = "TrackFerry JSON（.json · 保留完整元数据）", Tag = "json" });
        panel.Children.Add(formatCombo);

        var dialog = new ContentDialog
        {
            RequestedTheme = DialogLook.Theme,
            Foreground = DialogLook.Ink,
            BorderBrush = DialogLook.Line,
            CornerRadius = DialogLook.Corner,
            XamlRoot = host.XamlRoot,
            Title = "导出歌单",
            Content = panel,
            PrimaryButtonText = "下一步并保存",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;

        var format = (formatCombo.SelectedItem as ComboBoxItem)?.Tag as string ?? "m3u8";
        var ext = format == "json" ? ".json" : ".m3u8";
        var (ok, content, err) = await services.ActiveRepository.ExportPlaylistTextAsync(guid, format);
        if (!ok)
        {
            services.MainWindow?.ShowToast(string.IsNullOrWhiteSpace(err) ? "导出失败" : err);
            return;
        }

        var hwnd = services.MainWindow is not null ? WindowNative.GetWindowHandle(services.MainWindow) : IntPtr.Zero;
        if (hwnd == IntPtr.Zero) return;

        var safeName = string.Concat((displayName ?? "playlist").Select(ch => Path.GetInvalidFileNameChars().Contains(ch) ? '_' : ch)).Trim();
        if (string.IsNullOrWhiteSpace(safeName)) safeName = "playlist";

        var picker = new FileSavePicker { SuggestedFileName = safeName };
        InitializeWithWindow.Initialize(picker, hwnd);
        picker.FileTypeChoices.Add(format == "json" ? "TrackFerry JSON" : "M3U8 歌单", new List<string> { ext });
        var file = await picker.PickSaveFileAsync();
        if (file is null) return;

        await File.WriteAllTextAsync(file.Path, content);
        services.MainWindow?.ShowToast($"已导出至 {file.Name}");
    }

    private async Task ShowImportPlaylistDialogAsync()
    {
        var palette = _services.ThemeManager.CurrentPalette;
        var root = new StackPanel { Spacing = 12, MinWidth = 520, MaxWidth = 600 };

        // Step 1：导入源
        var step1Panel = new StackPanel { Spacing = 10 };
        step1Panel.Children.Add(new TextBlock
        {
            Text = "支持 .m3u8 / .m3u、TrackFerry JSON、CSV（Spotify/Apple Music 等）或每行一首「歌手 - 歌名」纯文本。",
            FontSize = 12,
            Foreground = new SolidColorBrush(palette.Ink2),
            TextWrapping = TextWrapping.Wrap
        });

        var fileBar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var pickFileBtn = new Button { Content = "选择本地文件", Padding = new Thickness(14, 3, 14, 3) };
        var pickedFileLabel = new TextBlock
        {
            Text = "或直接粘贴歌单内容到下方",
            FontSize = 12,
            Foreground = new SolidColorBrush(palette.Ink3),
            VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis
        };
        fileBar.Children.Add(pickFileBtn);
        fileBar.Children.Add(pickedFileLabel);
        step1Panel.Children.Add(fileBar);

        var nameBox = new TextBox
        {
            Header = "歌单名称（可选，留空自动使用文件名或默认名）",
            PlaceholderText = "例如：周末开车歌单"
        };
        step1Panel.Children.Add(nameBox);

        var contentBox = new TextBox
        {
            Header = "歌单内容",
            PlaceholderText = "粘贴 M3U8 / JSON / CSV，或每行一首如：\n周杰伦 - 晴天\n陈奕迅 - 富士山下",
            AcceptsReturn = true,
            TextWrapping = TextWrapping.Wrap,
            Height = 160
        };
        ScrollViewer.SetVerticalScrollBarVisibility(contentBox, ScrollBarVisibility.Auto);
        step1Panel.Children.Add(contentBox);

        var previewBtnRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var analyzeBtn = new Button
        {
            Content = "解析并匹配曲库",
            Padding = new Thickness(16, 3, 16, 3),
            Background = new SolidColorBrush(palette.Stone),
            Foreground = new SolidColorBrush(palette.Bg)
        };
        var step1Status = new TextBlock
        {
            FontSize = 12,
            Foreground = new SolidColorBrush(palette.Ink2),
            VerticalAlignment = VerticalAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        };
        previewBtnRow.Children.Add(analyzeBtn);
        previewBtnRow.Children.Add(step1Status);
        step1Panel.Children.Add(previewBtnRow);

        // Step 2：预检结果
        var step2Panel = new StackPanel { Spacing = 10, Visibility = Visibility.Collapsed };
        var backBtn = new Button { Content = "← 重新选择内容", Style = (Style)Application.Current.Resources["TfCompactButtonStyle"], FontSize = 12 };
        var summaryStrip = new Grid { ColumnSpacing = 8 };
        for (var i = 0; i < 4; i++) summaryStrip.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var conflictPanel = new StackPanel { Spacing = 6, Visibility = Visibility.Collapsed };
        var conflictHint = new TextBlock { FontSize = 12, Foreground = new SolidColorBrush(palette.Stone), TextWrapping = TextWrapping.Wrap };
        var conflictCombo = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch, SelectedIndex = 0 };
        conflictCombo.Items.Add(new ComboBoxItem { Content = "合并去重（保留原歌单曲目，追加新命中）", Tag = "merge" });
        conflictCombo.Items.Add(new ComboBoxItem { Content = "新建副本（保留原歌单，另建一张新歌单）", Tag = "copy" });
        conflictCombo.Items.Add(new ComboBoxItem { Content = "覆盖替换（用本次导入结果覆盖原歌单）", Tag = "replace" });
        conflictPanel.Children.Add(conflictHint);
        conflictPanel.Children.Add(conflictCombo);

        var fallbackCheck = new CheckBox
        {
            Content = "保留曲库未找到的歌（在线兜底，日后补进曲库自动点亮）",
            IsChecked = true
        };
        var acquireCheck = new CheckBox
        {
            Content = "导入后把曲库没有的歌转存到曲库",
            IsChecked = false,
            IsEnabled = false,
            MinHeight = 0
        };
        var acquireStatus = new TextBlock
        {
            FontSize = 11.5,
            Foreground = new SolidColorBrush(palette.Ink3),
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(28, 0, 0, 0)
        };
        var acquireCardStack = new StackPanel { Spacing = 2 };
        acquireCardStack.Children.Add(acquireCheck);
        acquireCardStack.Children.Add(acquireStatus);
        var acquireCard = new Border
        {
            Visibility = Visibility.Collapsed,
            CornerRadius = new CornerRadius(10),
            BorderThickness = new Thickness(1),
            BorderBrush = new SolidColorBrush(palette.Line),
            Background = new SolidColorBrush(palette.Panel),
            Padding = new Thickness(12, 8, 12, 10),
            Child = acquireCardStack
        };
        var acquireReady = false;
        var liveAcquireApi = _services.CanSettings && !_services.IsSandboxMode ? _services.LiveApiClient : null;
        if (liveAcquireApi is not null)
        {
            _ = LoadAcquireCapabilityAsync();
            async Task LoadAcquireCapabilityAsync()
            {
                var cap = await liveAcquireApi.GetAcquireBatchCapabilityAsync();
                if (!cap.Supported) return;
                acquireReady = cap.Ready;
                acquireCheck.IsEnabled = cap.Ready;
                if (!cap.Ready) acquireCheck.IsChecked = false;
                acquireStatus.Text = cap.Ready
                    ? "仅提交不在曲库的歌，复用转存队列在后台下载入库"
                    : cap.Error;
                acquireCard.Visibility = Visibility.Visible;
            }
        }

        var listTabsBar = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 6,
            Visibility = Visibility.Collapsed
        };
        var listTabsScroll = new ScrollViewer
        {
            HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
            VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
            Content = listTabsBar,
            Visibility = Visibility.Collapsed
        };

        var itemsStack = new StackPanel { Spacing = 6 };
        var itemsScroll = new ScrollViewer
        {
            MaxHeight = 250,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Content = itemsStack
        };

        var commitRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var commitBtn = new Button
        {
            Content = "确认导入",
            Padding = new Thickness(18, 3, 18, 3),
            Background = new SolidColorBrush(palette.Stone),
            Foreground = new SolidColorBrush(palette.Bg)
        };
        var step2Status = new TextBlock
        {
            FontSize = 12,
            Foreground = new SolidColorBrush(palette.Ink2),
            VerticalAlignment = VerticalAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        };
        commitRow.Children.Add(commitBtn);
        commitRow.Children.Add(step2Status);

        step2Panel.Children.Add(backBtn);
        step2Panel.Children.Add(summaryStrip);
        step2Panel.Children.Add(listTabsScroll);
        step2Panel.Children.Add(conflictPanel);
        step2Panel.Children.Add(fallbackCheck);
        step2Panel.Children.Add(acquireCard);
        step2Panel.Children.Add(itemsScroll);
        step2Panel.Children.Add(commitRow);

        // Step 3：导入结果与转存进度入口
        var step3Panel = new StackPanel { Spacing = 10, Visibility = Visibility.Collapsed };
        var step3List = new StackPanel { Spacing = 8 };
        var step3AcquireHost = new StackPanel { Spacing = 8 };
        step3Panel.Children.Add(step3List);
        step3Panel.Children.Add(step3AcquireHost);

        root.Children.Add(step1Panel);
        root.Children.Add(step2Panel);
        root.Children.Add(step3Panel);

        string? pendingBatchId = null;
        string pendingBatchName = "转存进度";

        var dialog = new ContentDialog
        {
            RequestedTheme = DialogLook.Theme,
            Foreground = DialogLook.Ink,
            BorderBrush = DialogLook.Line,
            CornerRadius = DialogLook.Corner,
            XamlRoot = XamlRoot,
            Title = "导入歌单",
            Content = root,
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Close
        };

        string? selectedFilename = null;
        PlaylistImportPreview? preview = null;
        var skippedMap = new Dictionary<string, bool>(StringComparer.Ordinal);
        var activePlIndex = 0;
        var visibleCap = 120;
        var readSeq = 0;
        var isReadingFile = false;
        const int MaxPlaylistItems = 2000;

        bool IsItemSkipped(int plIdx, PlaylistImportPreviewItem it)
        {
            var key = $"{plIdx}:{it.Index}";
            if (skippedMap.TryGetValue(key, out var s)) return s;
            return string.Equals(it.Status, "unmatched", StringComparison.OrdinalIgnoreCase);
        }

        int EffectiveCount(int plIdx, PlaylistImportPreviewList pl)
        {
            var includeFallback = fallbackCheck.IsChecked == true;
            var count = 0;
            foreach (var it in pl.Items)
            {
                if (IsItemSkipped(plIdx, it)) continue;
                if (string.Equals(it.Status, "unmatched", StringComparison.OrdinalIgnoreCase)) continue;
                if (!includeFallback && string.Equals(it.Status, "fallback", StringComparison.OrdinalIgnoreCase)) continue;
                count++;
            }
            return count;
        }

        string GetReplaceBlockReason(PlaylistImportPreview p)
        {
            var conflict = (conflictCombo.SelectedItem as ComboBoxItem)?.Tag as string ?? "merge";
            if (!string.Equals(conflict, "replace", StringComparison.Ordinal)) return "";
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            for (var i = 0; i < p.Playlists.Count; i++)
            {
                var pl = p.Playlists[i];
                if (pl.IsFavorites) continue;
                var eff = EffectiveCount(i, pl);
                if (!string.IsNullOrWhiteSpace(pl.ExistingId) && eff == 0)
                    return $"「{pl.Name}」有效歌曲为 0 首，已阻止覆盖替换以免清空原歌单";
                if (!string.IsNullOrWhiteSpace(pl.ExistingId) && eff > MaxPlaylistItems)
                    return $"「{pl.Name}」有效歌曲超过 {MaxPlaylistItems} 首上限，禁止覆盖替换以免截断";
                var nameKey = pl.Name.Trim();
                if (!string.IsNullOrEmpty(nameKey) && !seen.Add(nameKey))
                    return $"同批包含重名歌单「{pl.Name}」，请改用合并或新建副本";
            }
            return "";
        }

        void UpdateCommitState()
        {
            if (preview is null) return;
            var totalEff = 0;
            for (var i = 0; i < preview.Playlists.Count; i++)
                totalEff += EffectiveCount(i, preview.Playlists[i]);
            var blockReason = GetReplaceBlockReason(preview);
            commitBtn.Content = $"确认导入（{totalEff} 首）";
            commitBtn.IsEnabled = totalEff > 0 && string.IsNullOrEmpty(blockReason);
            if (!string.IsNullOrEmpty(blockReason))
            {
                step2Status.Text = blockReason;
                step2Status.Foreground = new SolidColorBrush(palette.Bad);
            }
            else if (totalEff == 0)
            {
                step2Status.Text = "当前没有可写入的有效歌曲";
                step2Status.Foreground = new SolidColorBrush(palette.Bad);
            }
            else
            {
                step2Status.Text = $"识别格式：{preview.DetectedFormat.ToUpperInvariant()} · 共 {preview.Playlists.Count} 张歌单 · 将写入 {totalEff} 首";
                step2Status.Foreground = new SolidColorBrush(palette.Ink2);
            }
        }

        Border BuildKpi(string label, int count, global::Windows.UI.Color accent)
        {
            return new Border
            {
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(10, 8, 10, 8),
                Background = new SolidColorBrush(palette.Elevated),
                BorderBrush = new SolidColorBrush(palette.Line),
                BorderThickness = new Thickness(1),
                Child = new StackPanel
                {
                    Spacing = 2,
                    Children =
                    {
                        new TextBlock { Text = count.ToString(), FontSize = 18, FontWeight = FontWeights.Bold, Foreground = new SolidColorBrush(accent) },
                        new TextBlock { Text = label, FontSize = 11, Foreground = new SolidColorBrush(palette.Ink3) }
                    }
                }
            };
        }

        void RenderActivePlaylistItems()
        {
            if (preview is null || preview.Playlists.Count == 0) return;
            var plIdx = Math.Clamp(activePlIndex, 0, preview.Playlists.Count - 1);
            var pl = preview.Playlists[plIdx];

            listTabsBar.Children.Clear();
            if (preview.Playlists.Count > 1)
            {
                listTabsScroll.Visibility = Visibility.Visible;
                listTabsBar.Visibility = Visibility.Visible;
                for (var i = 0; i < preview.Playlists.Count; i++)
                {
                    var capturedIdx = i;
                    var tabPl = preview.Playlists[i];
                    var eff = EffectiveCount(i, tabPl);
                    var isCurrent = i == plIdx;
                    var tabBtn = new Button
                    {
                        Content = $"{tabPl.Name}（{eff}）",
                        FontSize = 12,
                        CornerRadius = new CornerRadius(8),
                        Padding = new Thickness(10, 4, 10, 4),
                        Background = new SolidColorBrush(isCurrent ? palette.Stone : palette.Elevated),
                        Foreground = new SolidColorBrush(isCurrent ? palette.Bg : palette.Ink),
                        BorderBrush = new SolidColorBrush(isCurrent ? palette.Stone : palette.Line),
                        BorderThickness = new Thickness(1)
                    };
                    tabBtn.Click += (_, _) =>
                    {
                        activePlIndex = capturedIdx;
                        visibleCap = 120;
                        RenderActivePlaylistItems();
                    };
                    listTabsBar.Children.Add(tabBtn);
                }
            }
            else
            {
                listTabsScroll.Visibility = Visibility.Collapsed;
                listTabsBar.Visibility = Visibility.Collapsed;
            }

            itemsStack.Children.Clear();
            var cap = Math.Min(pl.Items.Count, visibleCap);
            for (var i = 0; i < cap; i++)
            {
                var item = pl.Items[i];
                var key = $"{plIdx}:{item.Index}";
                var isUnmatched = string.Equals(item.Status, "unmatched", StringComparison.OrdinalIgnoreCase);
                var isSkipped = IsItemSkipped(plIdx, item);

                var row = new Grid { ColumnSpacing = 8 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var chk = new CheckBox
                {
                    IsChecked = !isSkipped,
                    IsEnabled = !isUnmatched,
                    MinWidth = 0,
                    Padding = new Thickness(0)
                };
                chk.Checked += (_, _) =>
                {
                    skippedMap[key] = false;
                    UpdateCommitState();
                };
                chk.Unchecked += (_, _) =>
                {
                    skippedMap[key] = true;
                    UpdateCommitState();
                };

                var title = !string.IsNullOrWhiteSpace(item.MatchedTitle) ? item.MatchedTitle : item.RawTitle;
                var artist = !string.IsNullOrWhiteSpace(item.MatchedArtist) ? item.MatchedArtist : item.RawArtist;
                var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                info.Children.Add(new TextBlock
                {
                    Text = string.IsNullOrWhiteSpace(artist) ? title : $"{title} · {artist}",
                    FontSize = 12.5,
                    Foreground = new SolidColorBrush(isUnmatched ? palette.Ink3 : palette.Ink),
                    TextTrimming = TextTrimming.CharacterEllipsis
                });

                var tagLabel = item.Status switch
                {
                    "library" => string.IsNullOrWhiteSpace(item.MatchedFormat) ? "曲库" : $"曲库·{item.MatchedFormat}",
                    "online" => "在线",
                    "fallback" => "歌名兜底",
                    _ => "未命中"
                };
                var badge = new TextBlock
                {
                    Text = tagLabel,
                    FontSize = 11,
                    Foreground = new SolidColorBrush(item.Status == "library" ? palette.Stone : palette.Ink3),
                    VerticalAlignment = VerticalAlignment.Center
                };

                Grid.SetColumn(info, 1);
                Grid.SetColumn(badge, 2);
                row.Children.Add(chk);
                row.Children.Add(info);
                row.Children.Add(badge);
                itemsStack.Children.Add(row);
            }
            if (pl.Items.Count > cap)
            {
                var remaining = pl.Items.Count - cap;
                var moreBtn = new Button
                {
                    Content = $"再展开 {Math.Min(120, remaining)} 首（剩余 {remaining} 首）",
                    FontSize = 12,
                    CornerRadius = new CornerRadius(8),
                    Padding = new Thickness(12, 5, 12, 5),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 6, 0, 2)
                };
                moreBtn.Click += (_, _) =>
                {
                    visibleCap += 120;
                    RenderActivePlaylistItems();
                };
                itemsStack.Children.Add(moreBtn);
            }
            UpdateCommitState();
        }

        void RenderPreview(PlaylistImportPreview p)
        {
            summaryStrip.Children.Clear();
            var libCount = p.Playlists.Sum(x => x.MatchedLibrary);
            var onlineCount = p.Playlists.Sum(x => x.MatchedOnline);
            var fallbackCount = p.Playlists.Sum(x => x.FallbackName);
            var missCount = p.Playlists.Sum(x => x.Unmatched);

            var kpis = new[]
            {
                BuildKpi("曲库命中", libCount, palette.Stone),
                BuildKpi("在线匹配", onlineCount, palette.Teal),
                BuildKpi("歌名兜底", fallbackCount, palette.Ink),
                BuildKpi("未找到", missCount, palette.Ink3)
            };
            for (var i = 0; i < kpis.Length; i++)
            {
                Grid.SetColumn(kpis[i], i);
                summaryStrip.Children.Add(kpis[i]);
            }

            conflictCombo.SelectedIndex = 0;
            var conflicts = p.Playlists.Where(x => !x.IsFavorites && !string.IsNullOrWhiteSpace(x.ExistingId)).ToList();
            if (conflicts.Count > 0)
            {
                conflictPanel.Visibility = Visibility.Visible;
                conflictHint.Text = $"发现同名歌单：{string.Join("、", conflicts.Select(c => $"「{c.Name}」({c.ExistingCount} 首)"))}";
            }
            else
            {
                conflictPanel.Visibility = Visibility.Collapsed;
            }

            skippedMap.Clear();
            for (var pi = 0; pi < p.Playlists.Count; pi++)
            {
                var pl = p.Playlists[pi];
                foreach (var item in pl.Items)
                {
                    var key = $"{pi}:{item.Index}";
                    skippedMap[key] = string.Equals(item.Status, "unmatched", StringComparison.OrdinalIgnoreCase);
                }
            }
            activePlIndex = 0;
            visibleCap = 120;
            RenderActivePlaylistItems();
        }

        conflictCombo.SelectionChanged += (_, _) => UpdateCommitState();
        fallbackCheck.Checked += (_, _) =>
        {
            if (preview is not null && preview.Playlists.Count > 1) RenderActivePlaylistItems();
            else UpdateCommitState();
        };
        fallbackCheck.Unchecked += (_, _) =>
        {
            if (preview is not null && preview.Playlists.Count > 1) RenderActivePlaylistItems();
            else UpdateCommitState();
        };

        pickFileBtn.Click += async (_, _) =>
        {
            var hwnd = _services.MainWindow is not null ? WindowNative.GetWindowHandle(_services.MainWindow) : IntPtr.Zero;
            if (hwnd == IntPtr.Zero) return;
            var picker = new FileOpenPicker();
            InitializeWithWindow.Initialize(picker, hwnd);
            foreach (var ext in new[] { ".m3u8", ".m3u", ".json", ".csv", ".txt" }) picker.FileTypeFilter.Add(ext);
            var file = await picker.PickSingleFileAsync();
            if (file is null) return;
            var fi = new FileInfo(file.Path);
            if (fi.Length > 8L * 1024 * 1024)
            {
                step1Status.Text = "文件超过 8 MB 限制，请拆分后再试。";
                return;
            }
            var seq = ++readSeq;
            isReadingFile = true;
            analyzeBtn.IsEnabled = false;
            step1Status.Text = $"正在读取 {file.Name}…";
            try
            {
                var text = await File.ReadAllTextAsync(file.Path);
                if (seq != readSeq) return;
                selectedFilename = file.Name;
                pickedFileLabel.Text = $"已选：{file.Name}";
                if (string.IsNullOrWhiteSpace(nameBox.Text))
                {
                    nameBox.Text = Path.GetFileNameWithoutExtension(file.Name);
                }
                contentBox.Text = text;
                step1Status.Text = "文件已载入，点击「解析并匹配曲库」进行预检。";
            }
            catch (Exception ex)
            {
                if (seq != readSeq) return;
                step1Status.Text = $"读取文件失败：{ex.Message}";
            }
            finally
            {
                if (seq == readSeq)
                {
                    isReadingFile = false;
                    analyzeBtn.IsEnabled = true;
                }
            }
        };

        analyzeBtn.Click += async (_, _) =>
        {
            if (isReadingFile) return;
            if (string.IsNullOrWhiteSpace(contentBox.Text))
            {
                step1Status.Text = "请先选择文件或粘贴歌单内容。";
                return;
            }
            analyzeBtn.IsEnabled = false;
            step1Status.Text = "正在解析并匹配本地曲库…";
            try
            {
                var (ok, res, err) = await _services.ActiveRepository.PreviewPlaylistImportAsync(selectedFilename, contentBox.Text, nameBox.Text);
                if (!ok || res is null || res.Playlists.Count == 0)
                {
                    step1Status.Text = string.IsNullOrWhiteSpace(err) ? "未解析出有效歌曲条目" : err;
                    return;
                }
                preview = res;
                RenderPreview(res);
                step1Panel.Visibility = Visibility.Collapsed;
                step2Panel.Visibility = Visibility.Visible;
            }
            finally
            {
                analyzeBtn.IsEnabled = !isReadingFile;
            }
        };

        backBtn.Click += (_, _) =>
        {
            conflictCombo.SelectedIndex = 0;
            step2Panel.Visibility = Visibility.Collapsed;
            step1Panel.Visibility = Visibility.Visible;
        };

        commitBtn.Click += async (_, _) =>
        {
            if (preview is null) return;
            var blockReason = GetReplaceBlockReason(preview);
            if (!string.IsNullOrEmpty(blockReason))
            {
                UpdateCommitState();
                return;
            }
            commitBtn.IsEnabled = false;
            step2Status.Text = "正在写入歌单…";
            step2Status.Foreground = new SolidColorBrush(palette.Ink2);
            try
            {
                var conflict = (conflictCombo.SelectedItem as ComboBoxItem)?.Tag as string ?? "merge";
                var includeFallback = fallbackCheck.IsChecked == true;
                var commitLists = preview.Playlists.Select((pl, pi) => new PlaylistImportCommitList(
                    Name: pl.Name,
                    IsFavorites: pl.IsFavorites,
                    Items: pl.Items.Select(it =>
                    {
                        var skip = IsItemSkipped(pi, it);
                        return new PlaylistImportCommitItem(
                            TrackId: it.TrackId,
                            OnlineKey: it.OnlineKey,
                            Title: !string.IsNullOrWhiteSpace(it.MatchedTitle) ? it.MatchedTitle : it.RawTitle,
                            Artist: !string.IsNullOrWhiteSpace(it.MatchedArtist) ? it.MatchedArtist : it.RawArtist,
                            Album: !string.IsNullOrWhiteSpace(it.MatchedAlbum) ? it.MatchedAlbum : it.RawAlbum,
                            DurationMs: it.DurationMs,
                            Skip: skip);
                    }).ToList(),
                    ExpectedId: pl.ExistingId,
                    ExpectedHash: pl.ExistingHash)).ToList();

                var wantAcquire = acquireReady && acquireCheck.IsChecked == true;
                var (ok, res, err) = await _services.ActiveRepository.CommitPlaylistImportAsync(conflict, includeFallback, commitLists, wantAcquire);
                if (!ok || res is null)
                {
                    step2Status.Text = string.IsNullOrWhiteSpace(err) ? "导入失败" : err;
                    step2Status.Foreground = new SolidColorBrush(palette.Bad);
                    return;
                }
                if (_mode == "playlists") PlaylistsGridView.ItemsSource = await _services.ActiveRepository.GetPlaylistsAsync();
                else if (_mode == "wall") await RenderWallFrontAsync();

                if (!res.AcquireRequested)
                {
                    var addedTotal = res.Imported.Sum(x => x.Added);
                    _services.MainWindow?.ShowToast($"导入完成：新增 {addedTotal} 首（共 {res.Imported.Count} 张歌单）");
                    dialog.Hide();
                    return;
                }

                // 勾选自动转存时保留结果页，清晰展示导入与发起转存首数并提供「看进度」直达该批次。
                dialog.Title = "歌单已导入";
                step3List.Children.Clear();
                foreach (var item in res.Imported)
                {
                    var actionText = item.Action switch
                    {
                        "created" => "已新建",
                        "merged" => "已合并去重",
                        "replaced" => "已覆盖替换",
                        "copied" => "已建副本",
                        _ => item.Id == "favorites" ? "已合入收藏" : item.Action
                    };
                    var row = new StackPanel { Spacing = 2 };
                    row.Children.Add(new TextBlock
                    {
                        Text = item.Name,
                        FontWeight = FontWeights.SemiBold,
                        FontSize = 14,
                        Foreground = new SolidColorBrush(palette.Ink)
                    });
                    row.Children.Add(new TextBlock
                    {
                        Text = $"{actionText} · 写入 {item.Added} 首" + (item.Skipped > 0 ? $"，跳过 {item.Skipped} 首" : ""),
                        FontSize = 12,
                        Foreground = new SolidColorBrush(palette.Ink2)
                    });
                    if (!string.IsNullOrWhiteSpace(item.Warning))
                    {
                        row.Children.Add(new TextBlock
                        {
                            Text = item.Warning,
                            FontSize = 11.5,
                            Foreground = new SolidColorBrush(palette.Stone),
                            TextWrapping = TextWrapping.Wrap
                        });
                    }
                    step3List.Children.Add(row);
                }

                step3AcquireHost.Children.Clear();
                if (!string.IsNullOrWhiteSpace(res.AcquireError))
                {
                    step3AcquireHost.Children.Add(new TextBlock
                    {
                        Text = $"转存未发起：{res.AcquireError}",
                        FontSize = 12.5,
                        Foreground = new SolidColorBrush(palette.Bad),
                        TextWrapping = TextWrapping.Wrap
                    });
                }
                else
                {
                    var acquireText = res.AcquireSubmitted > 0
                        ? $"已发起 {res.AcquireSubmitted} 首转存到曲库"
                        : (!string.IsNullOrWhiteSpace(res.AcquireBatchId)
                            ? "没有需要新提交的歌，已在转存队列或已去重"
                            : "歌单里的歌都已在曲库中，无需转存");
                    var barGrid = new Grid { ColumnSpacing = 12 };
                    barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                    barGrid.Children.Add(new TextBlock
                    {
                        Text = acquireText,
                        FontSize = 13,
                        Foreground = new SolidColorBrush(palette.Ink),
                        VerticalAlignment = VerticalAlignment.Center,
                        TextWrapping = TextWrapping.Wrap
                    });
                    if (!string.IsNullOrWhiteSpace(res.AcquireBatchId) && liveAcquireApi is not null)
                    {
                        var progressBtn = new Button
                        {
                            Content = "看进度",
                            Padding = new Thickness(14, 4, 14, 4),
                            Background = new SolidColorBrush(palette.Stone),
                            Foreground = new SolidColorBrush(palette.Bg),
                            VerticalAlignment = VerticalAlignment.Center
                        };
                        var batchId = res.AcquireBatchId;
                        var batchName = string.IsNullOrWhiteSpace(res.AcquireBatchName) ? "转存进度" : res.AcquireBatchName;
                        progressBtn.Click += (_, _) =>
                        {
                            pendingBatchId = batchId;
                            pendingBatchName = batchName;
                            dialog.Hide();
                        };
                        Grid.SetColumn(progressBtn, 1);
                        barGrid.Children.Add(progressBtn);
                    }
                    step3AcquireHost.Children.Add(new Border
                    {
                        CornerRadius = new CornerRadius(10),
                        BorderThickness = new Thickness(1),
                        BorderBrush = new SolidColorBrush(palette.Line),
                        Background = new SolidColorBrush(palette.Panel),
                        Padding = new Thickness(12, 10, 12, 10),
                        Child = barGrid
                    });
                }

                step2Panel.Visibility = Visibility.Collapsed;
                step3Panel.Visibility = Visibility.Visible;
            }
            finally
            {
                UpdateCommitState();
            }
        };

        await dialog.ShowAsync();
        if (!string.IsNullOrWhiteSpace(pendingBatchId) && liveAcquireApi is not null)
        {
            await ShowAcquireBatchDialogAsync(liveAcquireApi, pendingBatchId, pendingBatchName);
        }
    }

    private async Task ShowAcquireBatchDialogAsync(HttpTrackFerryApiClient api, string batchId, string fallbackTitle)
    {
        var palette = _services.ThemeManager.CurrentPalette;
        var summaryText = new TextBlock
        {
            Text = "正在读取转存进度…",
            FontSize = 13.5,
            FontWeight = FontWeights.SemiBold,
            Foreground = new SolidColorBrush(palette.Ink),
            TextWrapping = TextWrapping.Wrap
        };
        var errorText = new TextBlock
        {
            FontSize = 12,
            Foreground = new SolidColorBrush(palette.Bad),
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed
        };
        var taskList = new StackPanel { Spacing = 6 };
        var taskScroll = new ScrollViewer
        {
            MaxHeight = 360,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Content = taskList
        };
        var actionsRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var refreshBtn = new Button
        {
            Content = "刷新",
            Style = (Style)Application.Current.Resources["TfCompactButtonStyle"],
            FontSize = 12
        };
        var settingsBtn = new Button
        {
            Content = "转存设置",
            Style = (Style)Application.Current.Resources["TfCompactButtonStyle"],
            FontSize = 12
        };
        actionsRow.Children.Add(refreshBtn);
        actionsRow.Children.Add(settingsBtn);

        var body = new StackPanel { Spacing = 10, MinWidth = 460 };
        body.Children.Add(summaryText);
        body.Children.Add(errorText);
        body.Children.Add(taskScroll);
        body.Children.Add(actionsRow);

        var batchDialog = new ContentDialog
        {
            Title = fallbackTitle,
            CloseButtonText = "关闭",
            XamlRoot = XamlRoot,
            Content = body
        };
        using var cts = new CancellationTokenSource();
        batchDialog.Closed += (_, _) => cts.Cancel();
        settingsBtn.Click += (_, _) =>
        {
            batchDialog.Hide();
            _services.MainWindow?.NavigateToSection("console", "settings:acquire");
        };

        async Task<bool> RefreshAsync()
        {
            var (ok, batch, err) = await api.GetAcquireBatchAsync(batchId, cts.Token);
            if (cts.IsCancellationRequested) return false;
            if (!ok || batch is null)
            {
                errorText.Text = string.IsNullOrWhiteSpace(err) ? "读取转存进度失败" : err;
                errorText.Visibility = Visibility.Visible;
                return false;
            }
            errorText.Visibility = Visibility.Collapsed;
            batchDialog.Title = string.IsNullOrWhiteSpace(batch.Name) ? fallbackTitle : batch.Name;
            summaryText.Text = batch.SummaryText();
            taskList.Children.Clear();
            foreach (var item in batch.Tasks)
            {
                var (label, tone) = item.Status;
                var toneColor = tone switch
                {
                    AcquireTone.Error => palette.Bad,
                    AcquireTone.Attention => palette.Stone,
                    AcquireTone.Success => palette.Ok,
                    _ => palette.Ink2
                };
                var row = new Grid { ColumnSpacing = 8, Padding = new Thickness(8, 6, 8, 6) };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var info = new StackPanel { Spacing = 2 };
                info.Children.Add(new TextBlock
                {
                    Text = string.IsNullOrWhiteSpace(item.Artist) ? item.Title : $"{item.Title} · {item.Artist}",
                    FontSize = 12.5,
                    Foreground = new SolidColorBrush(palette.Ink),
                    TextTrimming = TextTrimming.CharacterEllipsis
                });
                var detail = item.Explanation(retryHere: true);
                if (!string.IsNullOrWhiteSpace(detail))
                {
                    info.Children.Add(new TextBlock
                    {
                        Text = detail,
                        FontSize = 11.5,
                        Foreground = new SolidColorBrush(tone == AcquireTone.Error ? palette.Bad : palette.Ink3),
                        TextWrapping = TextWrapping.Wrap
                    });
                }
                row.Children.Add(info);
                var statusLabel = new TextBlock
                {
                    Text = label,
                    FontSize = 12,
                    Foreground = new SolidColorBrush(toneColor),
                    VerticalAlignment = VerticalAlignment.Center
                };
                Grid.SetColumn(statusLabel, 1);
                row.Children.Add(statusLabel);
                if (item.CanRetry)
                {
                    var retryBtn = new Button
                    {
                        Content = "重试",
                        Style = (Style)Application.Current.Resources["TfCompactButtonStyle"],
                        FontSize = 11.5,
                        VerticalAlignment = VerticalAlignment.Center
                    };
                    var taskId = item.Id;
                    retryBtn.Click += async (_, _) =>
                    {
                        retryBtn.IsEnabled = false;
                        await api.RetryAcquireTasksAsync(taskId, cts.Token);
                        await RefreshAsync();
                    };
                    Grid.SetColumn(retryBtn, 2);
                    row.Children.Add(retryBtn);
                }
                taskList.Children.Add(new Border
                {
                    CornerRadius = new CornerRadius(8),
                    BorderThickness = new Thickness(1),
                    BorderBrush = new SolidColorBrush(palette.Line),
                    Child = row
                });
            }
            return batch.IsActive;
        }

        refreshBtn.Click += async (_, _) => await RefreshAsync();
        _ = PollAsync();
        async Task PollAsync()
        {
            try
            {
                while (!cts.IsCancellationRequested)
                {
                    var active = await RefreshAsync();
                    if (!active || cts.IsCancellationRequested) break;
                    await Task.Delay(2400, cts.Token);
                }
            }
            catch (OperationCanceledException) { }
        }
        await batchDialog.ShowAsync();
    }
}
