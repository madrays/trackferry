using System.Globalization;
using TrackFerry.CoreBridge.Lyrics;

namespace TrackFerry.Desktop.Services;

internal static class StageStyles
{
    internal static readonly (string Id, string Label)[] Scenes =
        [("lake", "暮湖"), ("aurora", "流光"), ("paper", "留白")];
    internal static readonly (string Id, string Label)[] Covers =
        [("cover", "原封面"), ("vinyl", "黑胶"), ("pulse", "律动"), ("ripple", "水波"), ("print", "相纸"), ("glass", "玻璃封套")];
    internal static readonly (string Id, string Label)[] Lyrics =
        [("classic", "居中"), ("left", "左对齐"), ("stage", "大字"), ("air", "轻盈")];
    internal static readonly (string Id, string Label)[] Waves =
        [("flow", "流光"), ("bars", "柱状"), ("blocks", "电平"), ("mirror", "镜像"), ("dots", "点阵"), ("off", "关闭")];

    internal static string Resolve((string Id, string Label)[] choices, string? value) =>
        choices.FirstOrDefault(choice => choice.Id == value).Id ?? choices[0].Id;

    /// <summary>每个完整的字（组合字符、表情算一个）在哪里结束，以及到它为止的显示宽度。</summary>
    internal static (int End, double Width)[] SweepStops(string text)
    {
        var starts = StringInfo.ParseCombiningCharacters(text);
        var stops = new (int End, double Width)[starts.Length];
        var width = 0.0;
        for (var i = 0; i < starts.Length; i++)
        {
            var end = i + 1 < starts.Length ? starts[i + 1] : text.Length;
            width += LrcParser.TextWidth(text.AsSpan(starts[i], end - starts[i]));
            stops[i] = (end, width);
        }
        return stops;
    }

    /// <summary>正在唱哪个字（从第几个字符到第几个字符），这个字唱了多少。</summary>
    internal static (int Start, int End, double Part) SweepAt((int End, double Width)[] stops, double progress)
    {
        if (stops.Length == 0 || !double.IsFinite(progress) || progress <= 0) return default;
        var sung = stops[^1].Width * Math.Min(1, progress) - 1e-6; // 唱完一个字时，不提前点亮下一个
        var low = 0;
        var high = stops.Length - 1;
        while (low < high)
        {
            var mid = low + (high - low) / 2;
            if (stops[mid].Width < sung) low = mid + 1;
            else high = mid;
        }
        var (start, before) = low == 0 ? (0, 0d) : stops[low - 1];
        var (end, width) = stops[low];
        return (start, end, Math.Clamp((sung - before) / (width - before), 0, 1));
    }

    /// <summary>保留副屏负坐标。工作区小于窗口时保持工具条居中，顶边可见。</summary>
    internal static (int X, int Y) LyricsPosition(int x, int y, int width, int height,
        int left, int top, int right, int bottom)
    {
        var maxX = right - width;
        return (maxX < left ? left + (maxX - left) / 2 : Math.Clamp(x, left, maxX),
            Math.Clamp(y, top, Math.Max(top, bottom - height)));
    }

    /// <summary>该点亮到第几个字符：正在唱的字一开口就整个点亮，不会切开表情或组合字符。</summary>
    internal static int HighlightLength((int End, double Width)[] stops, double progress) => SweepAt(stops, progress).End;
}
