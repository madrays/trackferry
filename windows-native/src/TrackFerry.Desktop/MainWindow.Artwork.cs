using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using TrackFerry.Desktop.Controls;
using Windows.Foundation;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    private readonly PlayerArtwork _artwork = new();
    private bool _stageOpen;
    private CompositionScopedBatch? _stageFade;

    private void ConfigurePanelMotion() => Motion.FadeVisibility(RightDrawerBorder, DeviceSwitchDrawer,
        GlobalCommentsDrawer, GlobalEqualizerPanel, GlobalThemePanel, GlobalPlaylistSheet, GlobalAnnouncePanel);

    private void OnPanelMotionChanged(global::Windows.UI.ViewManagement.UISettings sender, object args)
        => DispatcherQueue.TryEnqueue(ConfigurePanelMotion);

    internal void QueueArtworkLayout()
    {
        RootShell.LayoutUpdated -= OnArtworkLayout;
        RootShell.LayoutUpdated += OnArtworkLayout;
    }

    private void OnArtworkLayout(object? sender, object args)
    {
        RootShell.LayoutUpdated -= OnArtworkLayout;
        PositionArtwork();
    }

    internal void PositionArtwork()
    {
        var stage = _stageOpen ? _immersiveOverlayPage : null;
        var anchor = stage?.CoverAnchor;
        ArtworkLayer.Visibility = NativeUpdateGate.Visibility != Visibility.Visible &&
            FloatingPlayerCapsule.Visibility == Visibility.Visible && (stage == null || anchor != null)
            ? Visibility.Visible : Visibility.Collapsed;
        if (ArtworkLayer.Visibility != Visibility.Visible) return;
        var target = anchor ?? BarCoverBox;
        if (!target.IsLoaded || target.ActualWidth == 0) return;
        var rect = target.TransformToVisual(ArtworkLayer).TransformBounds(new Rect(0, 0, target.ActualWidth, target.ActualHeight));
        if (stage != null)
        {
            var scale = rect.Width / target.ActualWidth;
            // Front 的淡入淡出走合成 Visual，这里用 RenderTransform，避开同一元素混用的“拒绝访问”。
            stage.Front.RenderTransform = new CompositeTransform { TranslateX = rect.X, TranslateY = rect.Y, ScaleX = scale, ScaleY = scale };
        }
        _artwork.Place(rect, (float)target.ActualWidth, (float)BarCoverBox.CornerRadius.TopLeft,
            stage == null ? "dock" : _services.StageCoverStyle, stage != null || _stageFade != null);
    }

    private void ShowStage(bool open)
    {
        var page = _immersiveOverlayPage!;
        var host = ElementCompositionPreview.GetElementVisual(ImmersiveOverlayHost);
        var interrupted = _stageFade != null;
        var batch = _stageFade = host.Compositor.CreateScopedBatch(CompositionBatchTypes.Animation);
        var animate = Motion.Enabled && FloatingPlayerCapsule.Visibility == Visibility.Visible;
        if (animate)
        {
            foreach (var layer in new UIElement[] { ImmersiveOverlayHost, StageOverlays, page.Front })
                Motion.Fade(layer, open && !interrupted ? 0 : null, open ? 1 : 0, PlayerArtwork.Duration);
        }
        else
        {
            host.Opacity = open ? 1 : 0;
            ElementCompositionPreview.GetElementVisual(StageOverlays).Opacity = open ? 1 : 0;
            ElementCompositionPreview.GetElementVisual(page.Front).Opacity = open ? 1 : 0;
        }
        PositionArtwork();
        QueueArtworkLayout();
        batch.Completed += (_, _) =>
        {
            if (_stageFade != batch) return;
            _stageFade = null;
            if (open) return;
            ImmersiveOverlayHost.Visibility = Visibility.Collapsed;
            ImmersiveOverlayHost.Children.Clear();
            StageOverlays.Children.Clear();
            ArtworkLayer.Children.Remove(page.Front);
            _immersiveOverlayPage = null;
        };
        batch.End();
    }
}
