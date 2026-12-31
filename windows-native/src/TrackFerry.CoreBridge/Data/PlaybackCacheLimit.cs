using System.Globalization;

namespace TrackFerry.CoreBridge.Data;

public static class PlaybackCacheLimit
{
    public const long Gb = 1L << 30;
    public const long Default = 4 * Gb;
    public const long Minimum = Gb / 4;

    // GB 沿用本机原来的 1024 进制。十位小数的精度足以往返任意整数个字节。
    public static bool TryParse(string? input, out long bytes)
    {
        bytes = 0;
        var text = input?.Trim();
        if (string.IsNullOrEmpty(text) || text.Length > 32) return false;
        if (CultureInfo.CurrentCulture.NumberFormat.NumberDecimalSeparator == ",")
            text = text.Replace(',', '.');
        var point = text.IndexOf('.');
        if (point >= 0 && (point == text.Length - 1 || text.Length - point > 11)) return false;
        if (text.Any(c => !char.IsAsciiDigit(c) && c != '.') ||
            !decimal.TryParse(text, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var gb) ||
            gb < (decimal)Minimum / Gb || gb > (decimal)long.MaxValue / Gb + 1) return false;
        var rounded = decimal.Round(gb * Gb, 0, MidpointRounding.AwayFromZero);
        if (rounded > long.MaxValue) return false;
        bytes = (long)rounded;
        return true;
    }

    public static string Format(long bytes)
    {
        var gb = (decimal)bytes / Gb;
        for (var digits = 0; digits < 10; digits++)
        {
            var rounded = decimal.Round(gb, digits);
            if (decimal.Round(rounded * Gb, 0, MidpointRounding.AwayFromZero) == bytes)
                return rounded.ToString("0.##########", CultureInfo.InvariantCulture);
        }
        return gb.ToString("0.##########", CultureInfo.InvariantCulture);
    }
}
