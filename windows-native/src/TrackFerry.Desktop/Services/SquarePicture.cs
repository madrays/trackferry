using Windows.Graphics.Imaging;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;
using WinRT.Interop;

namespace TrackFerry.Desktop.Services;

internal static class SquarePicture
{
    public static async Task<byte[]?> PickAsync(uint size)
    {
        if (AppServices.Instance.MainWindow is not { } window) return null;
        var picker = new FileOpenPicker();
        InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(window));
        foreach (var extension in new[] { ".jpg", ".jpeg", ".png", ".webp", ".gif" }) picker.FileTypeFilter.Add(extension);
        var file = await picker.PickSingleFileAsync();
        if (file == null) return null;
        using var input = await file.OpenReadAsync();
        var decoder = await BitmapDecoder.CreateAsync(input);
        var width = decoder.OrientedPixelWidth;
        var height = decoder.OrientedPixelHeight;
        var side = Math.Min(width, height);
        if (side == 0 || (long)width * height > 80_000_000) throw new InvalidDataException("请选择尺寸较小的图片");
        size = Math.Min(side, size);
        var scale = (double)size / side;
        var w = (uint)Math.Round(width * scale);
        var h = (uint)Math.Round(height * scale);
        var pixels = await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Ignore,
            new BitmapTransform
            {
                ScaledWidth = w, ScaledHeight = h, InterpolationMode = BitmapInterpolationMode.Fant,
                Bounds = new BitmapBounds { X = (w - size) / 2, Y = (h - size) / 2, Width = size, Height = size }
            }, ExifOrientationMode.RespectExifOrientation, ColorManagementMode.ColorManageToSRgb);
        using var output = new InMemoryRandomAccessStream();
        var encoder = await BitmapEncoder.CreateAsync(BitmapEncoder.JpegEncoderId, output);
        encoder.SetPixelData(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Ignore, size, size, 96, 96, pixels.DetachPixelData());
        await encoder.FlushAsync();
        using var reader = new DataReader(output.GetInputStreamAt(0));
        var bytes = new byte[output.Size];
        await reader.LoadAsync((uint)bytes.Length);
        reader.ReadBytes(bytes);
        return bytes;
    }
}
