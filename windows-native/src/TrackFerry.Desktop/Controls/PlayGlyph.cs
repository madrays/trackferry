using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Data;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;

namespace TrackFerry.Desktop.Controls;

/// <summary>
/// 自己画的播放/暂停图标：圆角三角和两根圆角竖条，替代系统字体里细线条的 Play/Pause。
/// 颜色跟随所在按钮的前景色。
/// </summary>
public sealed class PlayGlyph : UserControl
{
    public static readonly DependencyProperty IsPlayingProperty = DependencyProperty.Register(
        nameof(IsPlaying), typeof(bool), typeof(PlayGlyph), new PropertyMetadata(false, (d, _) => ((PlayGlyph)d).Redraw()));

    public static readonly DependencyProperty SizeProperty = DependencyProperty.Register(
        nameof(Size), typeof(double), typeof(PlayGlyph), new PropertyMetadata(14.0, (d, _) => ((PlayGlyph)d).Redraw()));

    /// <summary>true 画暂停（正在播放），false 画播放。</summary>
    public bool IsPlaying { get => (bool)GetValue(IsPlayingProperty); set => SetValue(IsPlayingProperty, value); }

    /// <summary>图标边长，和 FontIcon 的 FontSize 差不多大。</summary>
    public double Size { get => (double)GetValue(SizeProperty); set => SetValue(SizeProperty, value); }

    private readonly Canvas _canvas = new();

    public PlayGlyph()
    {
        IsHitTestVisible = false;
        HorizontalAlignment = HorizontalAlignment.Center;
        VerticalAlignment = VerticalAlignment.Center;
        Content = _canvas;
        Redraw();
    }

    private void Bound(Shape shape) =>
        shape.SetBinding(Shape.FillProperty, new Binding { Source = this, Path = new PropertyPath(nameof(Foreground)) });

    private void Redraw()
    {
        var s = Size;
        _canvas.Width = s;
        _canvas.Height = s;
        Width = s;
        Height = s;
        _canvas.Children.Clear();
        if (IsPlaying)
        {
            // 两根竖条：宽 0.28、高 0.82，间隔 0.2，圆角
            var w = s * 0.28;
            var h = s * 0.82;
            var gap = s * 0.2;
            var left = (s - (w * 2 + gap)) / 2;
            foreach (var x in new[] { left, left + w + gap })
            {
                var bar = new Rectangle { Width = w, Height = h, RadiusX = w * 0.32, RadiusY = w * 0.32 };
                Bound(bar);
                Canvas.SetLeft(bar, x);
                Canvas.SetTop(bar, (s - h) / 2);
                _canvas.Children.Add(bar);
            }
        }
        else
        {
            // 三角形：描同色粗边 + 圆角连接，得到圆润的角；整体右移一点，视觉上居中
            var r = s * 0.11;
            var tri = new Polygon
            {
                StrokeThickness = r * 2,
                StrokeLineJoin = PenLineJoin.Round,
                Points =
                {
                    new global::Windows.Foundation.Point(s * 0.24 + r, s * 0.12 + r),
                    new global::Windows.Foundation.Point(s * 0.92 - r, s * 0.5),
                    new global::Windows.Foundation.Point(s * 0.24 + r, s * 0.88 - r),
                },
            };
            Bound(tri);
            tri.SetBinding(Shape.StrokeProperty, new Binding { Source = this, Path = new PropertyPath(nameof(Foreground)) });
            _canvas.Children.Add(tri);
        }
    }
}
