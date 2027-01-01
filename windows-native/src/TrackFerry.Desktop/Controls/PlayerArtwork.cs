using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;
using Windows.UI;

namespace TrackFerry.Desktop.Controls;

// 底栏和舞台共用这一张图。固定画布只改变合成属性，Viewbox 的缩放由实际锚点决定。
// WinUI 里一个元素取过合成 Visual 后，再写它的 Translation、Scale 等 XAML 属性会抛“拒绝访问”。
// 要裁剪的 _face 和 Image 只用 Visual，其余只用 XAML 属性，两种写法不落在同一个元素上。
internal sealed class PlayerArtwork : Grid
{
    private const float Side = 320;
    private static readonly Vector3 Center = new(Side / 2, Side / 2, 0);
    private readonly Grid _frame = new() { CenterPoint = Center };
    private readonly Grid _face = new();
    private readonly Grid _photo = new() { CenterPoint = Center };
    private readonly Visual _faceVisual;
    private readonly CompositionRoundedRectangleGeometry _outline;
    private readonly Border _paper = new();
    private readonly Border _rim = new() { BorderThickness = new Thickness(1) };
    internal CoverImageView Image { get; } = new();
    private string? _style;
    private readonly RectangleClip _photoClip;
    internal float Spin { get; private set; }
    private Vector3 _position, _size;
    internal const int Duration = 300;

    internal PlayerArtwork()
    {
        Width = Height = Side;
        CenterPoint = Center;
        IsHitTestVisible = false;
        Children.Add(_frame);
        _frame.Children.Add(_face);
        _face.Children.Add(_paper);
        _face.Children.Add(_photo);
        _photo.Children.Add(Image);
        _face.Children.Add(_rim);
        var visual = _faceVisual = ElementCompositionPreview.GetElementVisual(_face);
        ElementCompositionPreview.SetIsTranslationEnabled(_face, true);
        visual.CenterPoint = Center;
        _outline = visual.Compositor.CreateRoundedRectangleGeometry();
        _outline.Size = new Vector2(Side);
        visual.Clip = visual.Compositor.CreateGeometricClip(_outline);
        _photoClip = visual.Compositor.CreateRectangleClip(0, 0, Side, Side);
        ElementCompositionPreview.GetElementVisual(Image).Clip = _photoClip;
        _face.Shadow = new ThemeShadow();
    }

    internal static float Diameter(string style) => style switch
    {
        "vinyl" => 206, "pulse" => 270, "ripple" => 264, "print" => 304, _ => Side
    };

    internal void Place(Rect bounds, float referenceSize, float dockRadius, string style, bool animate)
    {
        if (bounds.Width <= 0) return;
        var dock = style == "dock";
        var diameter = dock ? (float)bounds.Width : Diameter(style);
        var scale = (dock ? diameter : diameter * (float)bounds.Width / referenceSize) / Side;
        var position = new Vector3((float)(bounds.X + bounds.Width / 2), (float)(bounds.Y + bounds.Height / 2), 0) - Center;
        var size = new Vector3(scale, scale, 1);
        if (_style == style && _position == position && _size == size) return;
        var moving = animate && Motion.Enabled && _style != null;
        var time = TimeSpan.FromMilliseconds(Duration);
        TranslationTransition = moving ? new Vector3Transition { Duration = time } : null;
        ScaleTransition = moving ? new Vector3Transition { Duration = time } : null;
        Translation = _position = position;
        Scale = _size = size;
        if (style == _style) return;

        _face.Background = dock ? null : (Brush)Application.Current.Resources["TfElevatedBrush"];
        var print = style == "print";
        var radius = style switch
        {
            "dock" => dockRadius,
            "vinyl" or "pulse" or "ripple" => diameter / 2,
            "print" => 5, "glass" => 26, _ => 24
        };
        var target = new Vector2(radius * Side / diameter);
        // 位移和缩放用系统过渡，慢起慢收。圆角也走这条曲线，否则封面还没动，圆就先变方了。
        var ease = moving ? _outline.Compositor.CreateCubicBezierEasingFunction(new Vector2(.8f, 0), new Vector2(.2f, 1)) : null;
        if (moving)
        {
            var curve = _outline.Compositor.CreateVector2KeyFrameAnimation();
            curve.Duration = time;
            curve.InsertKeyFrame(1, target, ease);
            _outline.StartAnimation(nameof(_outline.CornerRadius), curve);
        }
        else _outline.CornerRadius = target;

        var lift = new Vector3(0, 0, dock ? 0 : 12);
        if (moving)
        {
            var raise = _faceVisual.Compositor.CreateVector3KeyFrameAnimation();
            raise.Duration = time;
            raise.InsertKeyFrame(1, lift, ease);
            _faceVisual.StartAnimation("Translation", raise);
        }
        else _faceVisual.Properties.InsertVector3("Translation", lift);
        _frame.RotationTransition = moving ? new ScalarTransition { Duration = time } : null;
        // 唱片随频谱转，外框补偿停下来的角度。反向点击时从当前合成值继续走。
        _frame.Rotation = style == "vinyl" ? 0 : (print ? -4 : 0) - Spin;
        _frame.ScaleTransition = moving ? new Vector3Transition { Duration = time } : null;
        _frame.Scale = Vector3.One;
        _paper.OpacityTransition = moving ? new ScalarTransition { Duration = time } : null;
        _paper.Opacity = print ? 1 : 0;
        _rim.OpacityTransition = moving ? new ScalarTransition { Duration = time } : null;
        _rim.CornerRadius = new CornerRadius(target.X);
        _rim.Opacity = print || style == "cover" ? 1 : 0;
        _photo.ScaleTransition = moving ? new Vector3Transition { Duration = time } : null;
        _photo.TranslationTransition = moving ? new Vector3Transition { Duration = time } : null;
        // 相纸上、左、右 12，下 38，另有 1 的描边。等比缩放后居中裁掉多出的高度。
        var inset = print ? 13 * Side / diameter : 0;
        var factor = 1 - inset * 2 / Side;
        _photo.Scale = new Vector3(factor, factor, 1);
        _photo.Translation = new Vector3(0, -inset, 0);
        if (moving)
        {
            var crop = _outline.Compositor.CreateScalarKeyFrameAnimation();
            crop.Duration = time;
            crop.InsertKeyFrame(1, inset / factor, ease);
            _photoClip.StartAnimation(nameof(_photoClip.Top), crop);
            crop.InsertKeyFrame(1, Side - inset / factor, ease);
            _photoClip.StartAnimation(nameof(_photoClip.Bottom), crop);
        }
        else
        {
            _photoClip.Top = inset / factor;
            _photoClip.Bottom = Side - inset / factor;
        }
        _style = style;
    }

    internal void SetPalette(Design.TrackFerryPalette palette)
    {
        _paper.Background = new SolidColorBrush(palette.IsDark ? Color.FromArgb(255, 236, 231, 222) : Color.FromArgb(255, 253, 250, 244));
        _rim.BorderBrush = new SolidColorBrush(palette.IsDark ? Color.FromArgb(42, 255, 255, 255)
            : Color.FromArgb(24, palette.Ink.R, palette.Ink.G, palette.Ink.B));
    }

    internal void FollowMusic(double angle, float beat)
    {
        if (_style == "vinyl")
        {
            Spin = (float)Math.IEEERemainder(angle, 360);
            _faceVisual.RotationAngleInDegrees = Spin;
        }
        if (_style is "pulse" or "ripple")
        {
            _frame.ScaleTransition = null;
            var bump = 1 + beat * .012f;
            _frame.Scale = new Vector3(bump, bump, 1);
        }
    }
}
