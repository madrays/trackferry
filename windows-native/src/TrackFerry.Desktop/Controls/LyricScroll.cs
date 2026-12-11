using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace TrackFerry.Desktop.Controls;

/// <summary>
/// 歌词列表的滚动：当前句停在正中，上一句和后几句都看得到（同网页和手机端）。
/// </summary>
internal static class LyricScroll
{
    /// <summary>上下各留半个列表高，第一句和最后一句也能滚到正中；列表变高变矮时重新居中。</summary>
    public static void KeepCentered(ListView list, Func<int> current)
    {
        list.SizeChanged += (_, e) =>
        {
            var half = Math.Max(72, e.NewSize.Height / 2 - 36);
            list.Padding = new Thickness(list.Padding.Left, half, list.Padding.Right, half);
            var idx = current();
            if (idx >= 0) Center(list, idx, animate: false);
        };
    }

    /// <summary>把第 idx 句滚到正中。那一行还没生成时先让它生成，下一拍再居中。</summary>
    public static void Center(ListView list, int idx, bool animate, bool retry = true)
    {
        if (list.ItemsSource is not System.Collections.IList items || idx < 0 || idx >= items.Count) return;
        if (FindScroller(list) is not { } sv || list.ContainerFromIndex(idx) is not FrameworkElement row)
        {
            list.ScrollIntoView(items[idx], ScrollIntoViewAlignment.Default);
            if (retry) list.DispatcherQueue.TryEnqueue(() => Center(list, idx, animate, retry: false));
            return;
        }
        var top = row.TransformToVisual(sv).TransformPoint(new global::Windows.Foundation.Point(0, 0)).Y + sv.VerticalOffset;
        var target = Math.Clamp(top + row.ActualHeight / 2 - sv.ViewportHeight / 2, 0, sv.ScrollableHeight);
        sv.ChangeView(null, target, null, !animate);
    }

    private static ScrollViewer? FindScroller(DependencyObject root)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is ScrollViewer sv) return sv;
            if (FindScroller(child) is { } found) return found;
        }
        return null;
    }
}
