using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Pages;

internal static class SongFilterMenu
{
    public static string Label(this SongFilter filter, int count) =>
        $"{Title(filter)} · {count:N0} 首";

    private static string Title(SongFilter filter) => filter switch
    {
        SongFilter.Library => "曲库已有",
        SongFilter.Missing => "只看缺歌",
        SongFilter.Playable => "只看可播",
        _ => "全部歌曲"
    };

    public static void Attach(DropDownButton button, Action<SongFilter> change)
    {
        var menu = new MenuFlyout();
        foreach (var filter in Enum.GetValues<SongFilter>())
        {
            var option = new MenuFlyoutItem { Text = Title(filter) };
            option.Click += (_, _) => change(filter);
            menu.Items.Add(option);
        }
        button.Flyout = menu;
    }
}
