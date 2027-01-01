using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using Windows.UI.ViewManagement;

namespace TrackFerry.Desktop.Controls;

// 只用于固定展示位。列表缩略图仍由原来的虚拟行加载。
public sealed class CoverImageView : Grid
{
    private Image? _pending;
    internal Image? Current { get; private set; }
    internal event Action<Image>? Opened;

    public ImageSource? Source
    {
        get => (_pending ?? Current)?.Source;
        set
        {
            if (_pending != null) Children.Remove(_pending);
            _pending = null;
            if (value == null)
            {
                Current = null;
                Children.Clear();
                return;
            }
            var image = new Image { Stretch = Stretch.UniformToFill, Opacity = 0 };
            _pending = image;
            image.ImageOpened += OnOpened;
            image.ImageFailed += OnFailed;
            Children.Add(image);
            image.Source = value;
        }
    }

    private void OnFailed(object sender, ExceptionRoutedEventArgs args)
    {
        if (ReferenceEquals(sender, _pending)) Source = null;
    }

    private void OnOpened(object sender, RoutedEventArgs args)
    {
        var image = (Image)sender;
        image.ImageOpened -= OnOpened;
        image.ImageFailed -= OnFailed;
        if (image != _pending) return;
        _pending = null;
        var old = Current;
        Current = image;
        image.Opacity = 1;
        if (old != null && Motion.Enabled)
        {
            var visual = ElementCompositionPreview.GetElementVisual(image);
            var batch = visual.Compositor.CreateScopedBatch(Microsoft.UI.Composition.CompositionBatchTypes.Animation);
            batch.Completed += (_, _) =>
            {
                if (old.Parent == this) Children.Remove(old);
                if (image == Current) Opened?.Invoke(image);
            };
            Motion.Fade(image, 0, 1, 160);
            batch.End();
            return;
        }
        if (old != null) Children.Remove(old);
        Opened?.Invoke(image);
    }
}

internal static class Motion
{
    internal static readonly UISettings Settings = new();
    internal static bool Enabled => Settings.AnimationsEnabled;

    internal static void Fade(UIElement element, float? from, float to, int ms)
    {
        var visual = ElementCompositionPreview.GetElementVisual(element);
        var fade = visual.Compositor.CreateScalarKeyFrameAnimation();
        fade.Duration = TimeSpan.FromMilliseconds(ms);
        if (from.HasValue) fade.InsertKeyFrame(0, from.Value);
        fade.InsertKeyFrame(1, to);
        visual.StartAnimation("Opacity", fade);
    }

    internal static void FadeVisibility(params UIElement[] panels)
    {
        foreach (var panel in panels)
        {
            var compositor = ElementCompositionPreview.GetElementVisual(panel).Compositor;
            var show = compositor.CreateScalarKeyFrameAnimation();
            show.Target = "Opacity";
            show.Duration = TimeSpan.FromMilliseconds(150);
            show.InsertKeyFrame(0, 0);
            show.InsertKeyFrame(1, 1);
            var hide = compositor.CreateScalarKeyFrameAnimation();
            hide.Target = "Opacity";
            hide.Duration = TimeSpan.FromMilliseconds(110);
            hide.InsertKeyFrame(1, 0);
            ElementCompositionPreview.SetImplicitShowAnimation(panel, Enabled ? show : null);
            ElementCompositionPreview.SetImplicitHideAnimation(panel, Enabled ? hide : null);
        }
    }
}
