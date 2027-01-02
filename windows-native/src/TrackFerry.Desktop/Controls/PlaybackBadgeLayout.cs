namespace TrackFerry.Desktop.Controls;

internal readonly record struct PlaybackBadgeLayout(
    double Width, double Height, double SourceTop, double SpecLeft, double SpecTop, bool Divide)
{
    public static PlaybackBadgeLayout Fit(double available, double sourceWidth, double sourceHeight,
        double gap, double specWidth, double specHeight)
    {
        if (sourceWidth == 0 || specWidth == 0)
            return new(Math.Max(sourceWidth, specWidth), Math.Max(sourceHeight, specHeight), 0, 0, 0, false);
        var width = sourceWidth + gap + specWidth;
        if (width > available)
            return new(Math.Max(sourceWidth, specWidth), sourceHeight + 4 + specHeight, 0, 0, sourceHeight + 4, false);

        var height = Math.Max(sourceHeight, specHeight);
        return new(width, height, (height - sourceHeight) / 2, width - specWidth, (height - specHeight) / 2, true);
    }
}
