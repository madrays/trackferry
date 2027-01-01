using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Controls;

public sealed partial class SettingRow : UserControl
{
    private readonly Dictionary<string, FrameworkElement> _forms = [];
    private readonly Dictionary<string, string> _status = [];
    private Action<Button>? _open;
    private string _selected = "";
    internal Button Header => Action;
    internal bool Expanded => Details.Visibility == Visibility.Visible;

    public SettingRow() => InitializeComponent();

    internal void Bind(Setting row, Action<Button>? open, Dictionary<string, FrameworkElement>? forms = null)
    {
        _open = open;
        Title.Text = row.Title;
        Summary = row.Hint;
        Drawing.Content = VoiceParts.Icon(row.IconPath(), 22, Drawing.Foreground);
        if (forms == null) return;
        _selected = row.Tabs?[0].Key ?? row.Key;
        foreach (var entry in row.Tabs ?? [row])
        {
            if (!forms.TryGetValue(entry.Key, out var form)) continue;
            _forms.Add(entry.Key, form);
            Details.Children.Add(form);
            if (row.Tabs == null) continue;
            var button = new Button { Content = entry.Title, Tag = entry.Key, HorizontalAlignment = HorizontalAlignment.Stretch };
            button.Click += (_, _) => Select(entry.Key);
            Grid.SetColumn(button, Tabs.ColumnDefinitions.Count);
            Tabs.ColumnDefinitions.Add(new ColumnDefinition());
            Tabs.Children.Add(button);
        }
        if (_forms.Count != 0) Arrow.Glyph = "\uE70D";
        if (row.Tabs != null)
        {
            Tabs.Visibility = Visibility.Visible;
            Select(_selected);
        }
    }

    internal string Summary
    {
        get => Value.Text;
        set
        {
            Value.Text = value;
            AutomationProperties.SetName(Action, $"{Title.Text}，{value}");
            ToolTipService.SetToolTip(Action, value);
        }
    }

    internal void SetStatus(string key, string text)
    {
        _status[key] = text;
        if (_selected == key) UpdateStatus();
    }

    internal string Status(string key) => _status.GetValueOrDefault(key, Summary);

    private void UpdateStatus()
    {
        TabStatus.Text = _status.GetValueOrDefault(_selected, "");
        TabStatus.Visibility = TabStatus.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
    }

    internal void Select(string key)
    {
        if (!_forms.ContainsKey(key)) return;
        _selected = key;
        foreach (var (id, panel) in _forms)
            panel.Visibility = id == key ? Visibility.Visible : Visibility.Collapsed;
        UpdateStatus();
        RefreshTheme();
    }

    internal void RefreshTheme()
    {
        if (Tabs.Children.Count == 0) return;
        var palette = AppServices.Instance.ThemeManager.CurrentPalette;
        Tabs.Background = Segmented.WellBrush(palette);
        foreach (Button button in Tabs.Children)
        {
            Segmented.StyleSegment(button, (string)button.Tag == _selected, palette, 13);
            button.Padding = new Thickness(2, 0, 2, 0);
        }
    }

    private void OnClick(object sender, RoutedEventArgs e)
    {
        if (_forms.Count == 0) _open?.Invoke(Action);
        else Expand(!Expanded);
    }

    internal void Expand(bool open)
    {
        Details.Visibility = open ? Visibility.Visible : Visibility.Collapsed;
        Arrow.Glyph = open ? "\uE70E" : "\uE70D";
    }
}
