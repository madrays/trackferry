using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using TrackFerry.Desktop.Controls;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    private Window? _compactWindow;
    private MvView? _compactView;
    internal bool VideoDetached => _compactWindow != null;

    internal void ToggleVideoWindow()
    {
        if (_services.Mv.Show == null) return;
        if (_compactWindow != null)
        {
            _services.ShowMainWindow();
            OpenImmersiveOverlay();
            ReleaseVideoWindow();
            _immersiveOverlayPage?.OnMvChanged();
            return;
        }

        var window = new Window { Title = "TrackFerry · MV" };
        try
        {
            var view = new MvView(compact: true);
            window.AppWindow.SetPresenter(AppWindowPresenterKind.CompactOverlay);
            window.Content = view;
            _compactWindow = window;
            _compactView = view;
            window.Closed += (_, _) =>
            {
                // 旧窗稍后才收到 Closed 时，不能关掉已经接回主窗或新开的 MV。
                if (_compactWindow != window) return;
                _compactWindow = null;
                _compactView = null;
                view.Refresh();
                _services.Mv.Close();
                _services.SetCompactShown(null);
            };
            window.AppWindow.Changed += (app, _) =>
            {
                if (_compactWindow == window) _services.SetCompactShown(app.IsVisible);
            };
            _immersiveOverlayPage?.OnMvChanged();
            window.Activate();
            _services.SetCompactShown(window.AppWindow.IsVisible);
            view.Refresh();
            CloseImmersiveOverlay();
        }
        catch (Exception)
        {
            if (_compactWindow == window) ReleaseVideoWindow();
            else window.Close();
            _immersiveOverlayPage?.OnMvChanged();
            ShowToast("系统暂时无法打开 MV 小窗");
        }
    }

    private void ReleaseVideoWindow()
    {
        if (_compactWindow is not { } old) return;
        _compactWindow = null;
        _compactView?.Refresh();
        _compactView = null;
        _services.SetCompactShown(null);
        old.Close();
    }
}
