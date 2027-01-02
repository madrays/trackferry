using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Windows.Foundation;

namespace TrackFerry.Desktop.Controls;

public sealed partial class PlaybackBadge : UserControl
{
    public PlaybackBadge() => InitializeComponent();

    internal void Show(PlaybackStore store, TrackItem track)
    {
        var source = store.ResolveTrackSource(track);
        var quality = store.PlaybackSpecFor(track);
        var known = !string.IsNullOrWhiteSpace(source.Source);
        var label = known ? source.Label : "";
        if (SourceLabel.Text != label) SourceLabel.Text = label;
        if (Spec.Text != quality) Spec.Text = quality;
        Spec.Visibility = string.IsNullOrWhiteSpace(quality) ? Visibility.Collapsed : Visibility.Visible;
        SourceGroup.Visibility = known ? Visibility.Visible : Visibility.Collapsed;
        Mark.SetSource(source.Source, source.Origin, source.Brand, tooltip: source.Tooltip);
        var tip = !known || string.IsNullOrWhiteSpace(source.Tooltip) ? quality :
            string.IsNullOrWhiteSpace(quality) ? source.Tooltip : $"{source.Tooltip} · {quality}";
        if (!Equals(ToolTipService.GetToolTip(this), tip)) ToolTipService.SetToolTip(this, tip);
        Visibility = known || !string.IsNullOrWhiteSpace(quality) ? Visibility.Visible : Visibility.Collapsed;
    }
}

// 两段各自量足可用宽度，合不拢时整段换行，分隔线只出现在同行的两段之间。
public sealed class PlaybackBadgePanel : Panel
{
    protected override Size MeasureOverride(Size availableSize)
    {
        foreach (var child in Children) child.Measure(new Size(availableSize.Width, double.PositiveInfinity));
        var layout = Fit(availableSize.Width);
        return new Size(layout.Width, layout.Height);
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        var layout = Fit(finalSize.Width);
        var source = Children[0].DesiredSize;
        var spec = Children[2].DesiredSize;
        Children[0].Arrange(new Rect(0, layout.SourceTop, source.Width, source.Height));
        Children[1].Opacity = layout.Divide ? 1 : 0;
        Children[1].Arrange(layout.Divide ? new Rect(source.Width, 0, Children[1].DesiredSize.Width, layout.Height) : default);
        Children[2].Arrange(new Rect(layout.SpecLeft, layout.SpecTop, spec.Width, spec.Height));
        return finalSize;
    }

    private PlaybackBadgeLayout Fit(double width)
    {
        var source = Children[0].DesiredSize;
        var spec = Children[2].DesiredSize;
        return PlaybackBadgeLayout.Fit(width, source.Width, source.Height, Children[1].DesiredSize.Width, spec.Width, spec.Height);
    }
}
