using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Data;
using TrackFerry.Desktop.Controls;

namespace TrackFerry.Desktop.Services;

public sealed partial class AppServices
{
    private List<DownloadFollow> _follows = [];
    private CancellationTokenSource? _fill;
    private DateTimeOffset _nextFill;
    internal bool CanFollow => !IsSandboxMode && SearchScope.Length > 0;
    internal DownloadFollow[] Following => CanFollow ? _follows.Where(x => x.Scope == SearchScope).ToArray() : [];
    internal string FollowLabel(string id) => Following.Any(x => x.Id == id) ? "停止自动下载" : "自动下载新歌";

    internal async Task ChangeFollowAsync(FrameworkElement owner, string id, string name)
    {
        if (!CanFollow) return;
        var scope = SearchScope;
        var old = Following.FirstOrDefault(x => x.Id == id);
        if (old == null)
        {
            var dialog = new ContentDialog
            {
                Title = $"自动下载「{name}」？", XamlRoot = owner.XamlRoot, RequestedTheme = DialogLook.Theme,
                Content = "应用打开时，用非计费网络补齐可下载的歌曲。移出列表后保留本机副本。",
                PrimaryButtonText = "开启", CloseButtonText = "取消"
            };
            if (await dialog.ShowAsync() != ContentDialogResult.Primary || scope != SearchScope || !owner.IsLoaded) return;
            _follows.Add(new(scope, id, name));
        }
        else _follows.Remove(old);
        SaveLocalPrefs();
        RestartDownloads();
    }

    internal void DownloadRemoved(CoreBridge.Models.DownloadTaskItem song)
    {
        var active = Following;
        if (active.Length == 0) return;
        RestartDownloads();
        foreach (var entry in active) entry.Skip(song);
        SaveLocalPrefs();
    }

    private void RestartDownloads()
    {
        _fill?.Cancel();
        _nextFill = default;
    }

    internal void CheckDownloads()
    {
        if (_follows.Count == 0 || _fill != null || DateTimeOffset.UtcNow < _nextFill || !_windowShown || _sessionLocked || IsExiting) return;
        _nextFill = DateTimeOffset.UtcNow.AddMinutes(1);
        var selected = Following;
        if (selected.Length == 0 || !CoreRepository.CanAutoDownload) return;
        _nextFill = DateTimeOffset.UtcNow.AddMinutes(10);
        _ = FillAsync(selected);
    }

    private async Task FillAsync(DownloadFollow[] selected)
    {
        using var run = _fill = new CancellationTokenSource();
        try
        {
            foreach (var entry in selected)
            {
                if (run.IsCancellationRequested || SearchScope != entry.Scope || !CoreRepository.CanAutoDownload) break;
                try { await CoreRepository.FillDownloadsAsync(entry, run.Token); }
                catch (OperationCanceledException) { break; }
                catch (Exception e) when (e is InvalidOperationException or IOException or HttpRequestException or System.Text.Json.JsonException)
                {
                    // 单张歌单暂时不可读，仍可检查下一张。下载失败沿用现有重试清单。
                }
            }
        }
        finally { if (_fill == run) _fill = null; }
    }
}
