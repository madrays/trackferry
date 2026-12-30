using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Controls;

/// <summary>设备卡片和音质设置共用。只显示服务端明确给出的选项，保存期间保留上次确认的值。</summary>
internal sealed class SpeakerWmaOptions
{
    private sealed class Option(bool value)
    {
        public bool Value = value;
        public bool Saving;
        public long Revision;
        public CheckBox? View;
    }

    private readonly Dictionary<string, Option> _options = new();
    private ITrackFerryApiClient? _owner;
    private long _revision;

    public async Task<IReadOnlyList<SpeakerDevice>> ReadAsync(AppServices services)
    {
        var api = services.ApiClient;
        var revision = ++_revision;
        var speakers = await api.GetSpeakersAsync();
        if (api != services.ApiClient) return [];
        if (api != _owner) _options.Clear();
        _owner = api;
        foreach (var speaker in speakers)
        {
            var id = speaker.DeviceId;
            if (!speaker.InAccount || speaker.WmaToMp3 is not bool value || string.IsNullOrWhiteSpace(id))
            {
                _options.Remove(id);
                continue;
            }
            // 读设备期间若刚保存成功，迟到的旧列表不能撤销回执。
            if (!_options.TryGetValue(id, out var option) || !option.Saving && option.Revision <= revision)
                _options[id] = new(value) { Revision = revision };
        }
        return speakers;
    }

    public CheckBox? Create(AppServices services, SpeakerDevice speaker, Action<ApiActionResult> feedback)
    {
        var id = speaker.DeviceId;
        var api = _owner;
        if (!services.CanSettings || api is null || api != services.ApiClient || !speaker.WmaToMp3.HasValue ||
            !_options.TryGetValue(id, out var option)) return null;
        var view = option.View = new CheckBox { Content = "WMA 转 MP3", IsChecked = option.Value, IsEnabled = !option.Saving };
        ToolTipService.SetToolTip(view, "默认直接播放原件。这台音箱放不了 WMA 时再开启。");
        bool Current() => services.CanSettings && api == services.ApiClient && _options.GetValueOrDefault(id) == option;
        view.Click += async (_, _) =>
        {
            var requested = view.IsChecked == true;
            view.IsChecked = option.Value;
            if (!Current() || option.Saving || requested == option.Value) return;
            option.Saving = true;
            view.IsEnabled = false;
            ApiActionResult result;
            try { result = await api.UpdateSpeakerWmaMp3Async(id, requested); }
            catch (Exception) { result = new(false, "音箱的 WMA 设置保存失败，请重试。"); }
            option.Saving = false;
            if (!Current()) return;
            if (result.Ok)
            {
                option.Value = requested;
                option.Revision = ++_revision;
            }
            // 刷新或换主题后控件可能已重建。
            if (option.View is { } active)
            {
                active.IsChecked = option.Value;
                active.IsEnabled = true;
            }
            feedback(result);
        };
        return view;
    }
}
