using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

public sealed partial class DownloadsPage : Page
{
    private readonly AppServices _services = AppServices.Instance;
    private CachePoolStatus? _status;
    private bool _saving;
    private int _refresh;

    public DownloadsPage()
    {
        InitializeComponent();
        Loaded += async (_, _) =>
        {
            _services.CoreRepository.StreamUsageChanged += OnStreamUsageChanged;
            await RefreshAsync();
        };
        Unloaded += (_, _) =>
        {
            _services.CoreRepository.StreamUsageChanged -= OnStreamUsageChanged;
            _refresh++;
        };
    }

    private void OnStreamUsageChanged() => DispatcherQueue.TryEnqueue(() =>
    {
        if (IsLoaded && !_saving && !_services.IsSandboxMode) _ = RefreshUsageAsync();
    });

    internal static string Size(long bytes) => bytes switch
    {
        0 => "0 GB",
        < 1024 * 1024 => $"{bytes / 1024d:0.#} KB",
        < PlaybackCacheLimit.Gb / 100 => $"{bytes / 1048576d:0.##} MB",
        _ => $"{bytes / (double)PlaybackCacheLimit.Gb:0.00} GB"
    };

    private void EnableEditing(bool enabled)
    {
        LimitInput.IsEnabled = LimitPresets.IsEnabled = SaveLimitButton.IsEnabled =
            WifiOnlySwitch.IsEnabled = ClearCacheButton.IsEnabled = enabled;
    }

    private async Task RefreshUsageAsync(bool resetInput = false)
    {
        var version = ++_refresh;
        var repository = _services.ActiveRepository;
        try
        {
            var status = await repository.GetCachePoolStatusAsync();
            if (version != _refresh || repository != _services.ActiveRepository) return;
            var limit = PlaybackCacheLimit.Format(status.LimitBytes);
            if (_status is null || resetInput) LimitInput.Text = limit;
            _status = status;
            CacheUsageText.Text = $"播放缓存  {Size(status.UsedBytes)} / {limit} GB · {status.CachedTrackCount} 首";
            CacheUsageBar.Value = Math.Clamp(100d * status.UsedBytes / status.LimitBytes, 0, 100);
            DownloadUsageText.Text = $"已下载  {Size(status.DownloadedBytes)} · {status.DownloadedTrackCount} 首 · 不占缓存额度";
            WifiOnlySwitch.IsOn = status.WifiOnlyLossless;
            CacheNotice.Text = status.CleanupFailed ? "部分缓存清理失败，请检查文件占用和目录权限后重试。"
                : status.UsedBytes > status.LimitBytes ? "正在使用的文件暂时超出上限，换歌或停止后会继续清理。" : "";
            CacheNotice.Visibility = CacheNotice.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            EnableEditing(!_saving);
        }
        catch (Exception)
        {
            if (version != _refresh) return;
            CacheNotice.Text = "无法读取缓存或下载清单，请检查保存位置和文件权限。";
            CacheNotice.Visibility = Visibility.Visible;
            if (_status is null) CacheUsageText.Text = "播放缓存暂不可用";
        }
    }

    private async Task RefreshAsync()
    {
        MediaPathText.Text = _services.CoreRepository.MediaRoot;
        await RefreshUsageAsync();
        try
        {
            if (!_services.IsSandboxMode)
            {
                var follows = _services.Following;
                FollowingPanel.Visibility = follows.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
                FollowingList.ItemsSource = follows;
                FollowingList.SelectedIndex = follows.Length > 0 ? 0 : -1;
                var failed = _services.CoreRepository.FailedDownloads();
                FailedItems.ItemsSource = failed;
                FailedItems.SelectedIndex = failed.Count > 0 ? 0 : -1;
                RetryPanel.Visibility = failed.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            }
            DownloadsListView.ItemsSource = await _services.ActiveRepository.GetDownloadTasksAsync();
        }
        catch (Exception) { _services.MainWindow?.ShowToast("无法读取下载记录，请检查保存位置"); }
    }

    private void OnPresetClick(object sender, RoutedEventArgs e)
    {
        if (sender is not MenuFlyoutItem { Tag: string value } || _saving) return;
        LimitInput.Text = value;
        LimitError.Visibility = Visibility.Collapsed;
    }

    private async void OnLimitKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != global::Windows.System.VirtualKey.Enter) return;
        e.Handled = true;
        await SaveLimitAsync();
    }

    private async void OnSaveLimitClick(object sender, RoutedEventArgs e) => await SaveLimitAsync();

    private async Task SaveLimitAsync()
    {
        if (!PlaybackCacheLimit.TryParse(LimitInput.Text, out var bytes))
        {
            LimitError.Text = "请输入至少 0.25 GB 的有效数字，例如 0.5 或 4。";
            LimitError.Visibility = Visibility.Visible;
            LimitInput.Focus(FocusState.Programmatic);
            return;
        }
        await SavePolicyAsync(bytes, null);
    }

    private async void OnWifiOnlyToggled(object sender, RoutedEventArgs e)
    {
        if (_status is null || _status.WifiOnlyLossless == WifiOnlySwitch.IsOn) return;
        await SavePolicyAsync(null, WifiOnlySwitch.IsOn);
    }

    private async Task SavePolicyAsync(long? bytes, bool? wifiOnly)
    {
        if (_saving || _status is null) return;
        _saving = true;
        _refresh++;
        EnableEditing(false);
        LimitError.Visibility = Visibility.Collapsed;
        try
        {
            await _services.ActiveRepository.UpdateCachePolicyAsync(bytes, wifiOnly);
            await RefreshUsageAsync(resetInput: bytes.HasValue);
            if (bytes.HasValue && _status.LimitBytes == bytes)
                _services.MainWindow?.ShowToast($"播放缓存上限已保存为 {PlaybackCacheLimit.Format(bytes.Value)} GB");
        }
        catch (Exception)
        {
            WifiOnlySwitch.IsOn = _status.WifiOnlyLossless;
            LimitError.Text = "设置未能保存，请检查可用空间和文件权限后重试。";
            LimitError.Visibility = Visibility.Visible;
        }
        finally
        {
            _saving = false;
            EnableEditing(true);
        }
    }

    private async void OnStopFollowing(object sender, RoutedEventArgs e)
    {
        if (FollowingList.SelectedItem is not DownloadFollow follow || !_services.Following.Contains(follow)) return;
        await _services.ChangeFollowAsync(this, follow.Id, follow.Name);
        await RefreshAsync();
    }

    private async void OnRemoveDownload(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: DownloadTaskItem song } button || _services.IsSandboxMode) return;
        var scope = _services.SearchScope;
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = Controls.DialogLook.Theme, Title = $"移除《{song.Title}》？",
            Content = $"只移除这份本机下载（{Size(song.DownloadedBytes)}），播放中的文件会在释放后移除。",
            PrimaryButtonText = "移除", CloseButtonText = "取消"
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary || scope != _services.SearchScope) return;
        button.IsEnabled = false;
        try
        {
            await _services.CoreRepository.RemoveDownloadAsync(song);
            if (scope == _services.SearchScope) _services.DownloadRemoved(song);
            if (IsLoaded && scope == _services.SearchScope) await RefreshAsync();
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) { if (scope == _services.SearchScope) _services.MainWindow?.ShowToast(ex.Message); }
        finally { button.IsEnabled = true; }
    }

    private async void OnRetryDownload(object sender, RoutedEventArgs e)
    {
        if (_services.IsSandboxMode || sender is not Button button ||
            FailedItems.SelectedItem is not TrackFerry.CoreBridge.Data.CoreMusicRepository.FailedDownload item) return;
        button.IsEnabled = false;
        try
        {
            var done = await _services.CoreRepository.RetryDownloadAsync(item);
            _services.MainWindow?.ShowToast(done.Status == "Completed" ? "下载完成" : "下载未完成，请检查网络和可用空间");
        }
        catch (Exception) { _services.MainWindow?.ShowToast("无法重试，请重新选择歌曲"); }
        finally { button.IsEnabled = true; await RefreshAsync(); }
    }

    private async void OnChooseFolder(object sender, RoutedEventArgs e)
    {
        if (_services.MainWindow is not { } window) return;
        try
        {
            var picker = new global::Windows.Storage.Pickers.FolderPicker();
            picker.FileTypeFilter.Add("*");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(window));
            if (await picker.PickSingleFolderAsync() is { } folder) await ChangeFolderAsync(folder.Path);
        }
        catch (Exception) { window.ShowToast("无法打开目录，请检查访问权限"); }
    }

    private async void OnResetFolder(object sender, RoutedEventArgs e) => await ChangeFolderAsync(null);

    private async Task ChangeFolderAsync(string? parent)
    {
        try
        {
            await Task.Run(() => _services.CoreRepository.SetMediaFolder(parent));
            await RefreshAsync();
            _services.MainWindow?.ShowToast("已更新保存位置");
        }
        catch (Exception) { _services.MainWindow?.ShowToast("无法写入所选目录，请检查可用空间和权限"); }
    }

    private async void OnClearCacheClick(object sender, RoutedEventArgs e)
    {
        if (_saving) return;
        _saving = true;
        EnableEditing(false);
        try
        {
            await _services.ActiveRepository.ClearCachePoolAsync();
            await RefreshUsageAsync();
        }
        catch (Exception) { _services.MainWindow?.ShowToast("无法清理播放缓存，请检查目录权限"); }
        finally
        {
            _saving = false;
            EnableEditing(_status is not null);
        }
    }
}
