using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Pages;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Controls;

internal static class DownloadDialog
{
    internal static async Task ShowAsync(FrameworkElement owner, IReadOnlyList<TrackItem> tracks,
        string range, Func<bool> current, CancellationToken ct = default)
    {
        var services = AppServices.Instance;
        var core = services.CoreRepository;
        var scope = services.SearchScope;
        bool Valid() => scope == services.SearchScope && !services.IsSandboxMode && current() && owner.IsLoaded;
        if (!Valid()) return;
        try
        {
            var plan = await core.PlanDownloadsAsync(tracks, ct);
            if (!Valid()) return;
            var network = plan.Network switch
            {
                PreloadConnection.Metered => "计费网络",
                PreloadConnection.Unmetered => "非计费网络",
                PreloadConnection.Restricted => "已限制流量",
                PreloadConnection.Offline => "已离线",
                _ => "网络费用未知"
            };
            var traffic = plan.Estimate is long n ? $"约 {DownloadsPage.Size(n)}" : "用量未知";
            var free = plan.Free is long f ? DownloadsPage.Size(f) : "未知";
            var dialog = new ContentDialog
            {
                XamlRoot = owner.XamlRoot, RequestedTheme = DialogLook.Theme, CornerRadius = DialogLook.Corner,
                Title = $"{range} · 可下载 {plan.Pending.Count:N0} 首",
                Content = $"已下载 {plan.Saved:N0} 首 · 跳过 {plan.Skipped:N0} 首\n{network} · {traffic} · 可用空间 {free}",
                PrimaryButtonText = "下载到本机", CloseButtonText = "取消",
                IsPrimaryButtonEnabled = plan.Pending.Count > 0 && plan.Network is not (PreloadConnection.Restricted or PreloadConnection.Offline)
            };
            if (await dialog.ShowAsync() != ContentDialogResult.Primary || !Valid()) return;
            var result = await core.DownloadAsync(plan, ct);
            if (scope == services.SearchScope) services.MainWindow?.ShowToast(result);
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) { if (Valid()) services.MainWindow?.ShowToast(ex.Message); }
    }
}
