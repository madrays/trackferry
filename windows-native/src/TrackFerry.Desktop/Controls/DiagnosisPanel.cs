using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;
using Windows.ApplicationModel.DataTransfer;

namespace TrackFerry.Desktop.Controls;

internal static class DiagnosisPanel
{
    public static Button Link(Diagnosis report, string label = "查看诊断", Action? refresh = null)
    {
        var button = new Button { Content = $"{label} · {report.Code} ›" };
        button.Click += (_, _) => Show(button.XamlRoot, report, refresh);
        return button;
    }

    public static async void Show(XamlRoot root, Diagnosis report, Action? refresh = null)
    {
        var dialog = new ContentDialog { Title = $"诊断现场 · {report.Code}", XamlRoot = root, CloseButtonText = "关闭" };
        dialog.Content = new ScrollViewer { Content = Body(report, dialog.Hide, refresh) };
        await dialog.ShowAsync();
    }

    public static StackPanel Body(Diagnosis report, Action? close = null, Action? refresh = null)
    {
        var services = AppServices.Instance;
        var api = services.ApiClient;
        var panel = new StackPanel { Spacing = 8 };
        TextBlock Line(string text, bool strong = false) => new()
        {
            Text = text, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true,
            FontSize = strong ? 17 : 13, FontWeight = strong ? FontWeights.SemiBold : FontWeights.Normal
        };
        void Render(Diagnosis d, bool first)
        {
            if (report.Check != null) panel.Children.Add(Line((first ? "复测" : "原记录") + " · " + d.Code));
            panel.Children.Add(Line(d.Reason, true));
            panel.Children.Add(Line(d.Advice));
            if (first)
            {
                var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                var note = Line("");
                var compare = d.Action is "mp3" or "tone" or "probe";
                if (d.Button != null && (!compare || report.Check == null && report.RunId > 0))
                {
                    var action = new Button { Content = d.Button };
                    action.Click += async (_, _) =>
                    {
                        if (api != services.ApiClient) return;
                        action.IsEnabled = false;
                        try
                        {
                            if (compare && services.LiveApiClient is { } live)
                            {
                                note.Text = "正在验证…";
                                report = await live.RecheckAsync(report);
                                if (api != services.ApiClient) return;
                                panel.Children.Clear();
                                Draw();
                                if (d.Action == "mp3") refresh?.Invoke();
                            }
                            else if (d.Action == "scan") note.Text = (await api.TriggerLibrarySyncAsync()).Message;
                            else if (d.Action == "cast") { await api.GetCastDevicesAsync(true); note.Text = "已请求搜索投屏设备"; }
                            else if (d.Action is "xiaomi" or "address" or "search" or "speakers")
                            {
                                close?.Invoke();
                                if (d.Action is "search" or "speakers") services.MainWindow?.NavigateToSection(d.Action);
                                else services.MainWindow?.NavigateToSection("console", "settings:" + d.Action);
                            }
                        }
                        catch (Exception e) { note.Text = e.Message; }
                        finally { action.IsEnabled = true; }
                    };
                    row.Children.Add(action);
                }
                var copy = new Button { Content = "复制诊断信息" };
                copy.Click += (_, _) =>
                {
                    var data = new DataPackage();
                    data.SetText(report.Copy);
                    Clipboard.SetContent(data);
                    note.Text = "已复制脱敏现场";
                };
                row.Children.Add(copy);
                panel.Children.Add(row);
                panel.Children.Add(note);
            }
            panel.Children.Add(Line("判断依据  " + d.Evidence));
            foreach (var pair in d.Fields.Chunk(2))
            {
                var grid = new Grid { ColumnSpacing = 12 };
                for (var i = 0; i < pair.Length; i++)
                {
                    grid.ColumnDefinitions.Add(new ColumnDefinition());
                    var text = Line(string.Join("  ", pair[i]));
                    if (pair[i][0] == d.Related) text.Foreground = new SolidColorBrush(services.ThemeManager.CurrentPalette.Stone);
                    Grid.SetColumn(text, i);
                    grid.Children.Add(text);
                }
                panel.Children.Add(grid);
            }
            if (d.Timeline != null) panel.Children.Add(Line("时间线 · 与上一步的间隔\n" + string.Join("\n", d.Timeline)));
        }
        void Draw()
        {
            if (report.Check != null) Render(report.Check, true);
            Render(report, report.Check == null);
        }
        Draw();
        return panel;
    }
}
