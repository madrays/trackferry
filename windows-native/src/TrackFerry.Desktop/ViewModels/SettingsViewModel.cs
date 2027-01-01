using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Design;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.ViewModels;

/// <summary>
/// 设置页本机状态视图模型：主题外观、WASAPI 输出与位完美采样率、ReplayGain、切歌淡化与托盘行为。
/// </summary>
public sealed partial class SettingsViewModel : ObservableObject
{
    private readonly AppServices _services = AppServices.Instance;

    [ObservableProperty] private ThemePreset _selectedTheme;
    [ObservableProperty] private AudioDeviceInfo? _selectedDevice;
    [ObservableProperty] private bool _isExclusiveMode;
    [ObservableProperty] private bool _autoSampleRateSwitch = true;
    [ObservableProperty] private ReplayGainMode _replayGainMode = ReplayGainMode.Track;
    [ObservableProperty] private int _crossfadeMs;
    [ObservableProperty] private bool _minimizeToTray = true;
    [ObservableProperty] private string _statusFeedback = string.Empty;

    public ObservableCollection<AudioDeviceInfo> AudioDevices { get; } = [];

    public SettingsViewModel()
    {
        _selectedTheme = _services.ThemeManager.CurrentPreset;
        _isExclusiveMode = _services.AudioEngine.OutputMode == WasapiOutputMode.ExclusiveBitPerfect;
        _autoSampleRateSwitch = _services.AudioEngine.AutoSampleRateSwitch;
        _replayGainMode = _services.AudioEngine.ReplayGainMode;
        _crossfadeMs = _services.AudioEngine.CrossfadeMs;
        _minimizeToTray = _services.MinimizeToTrayOnClose;

        RefreshAudioDevices();
    }

    public void RefreshAudioDevices(IReadOnlyList<AudioDeviceInfo>? devices = null)
    {
        AudioDevices.Clear();
        foreach (var dev in devices ?? _services.AudioEngine.EnumerateDevices())
        {
            AudioDevices.Add(dev);
        }
        SelectedDevice = AudioDevices.FirstOrDefault(d => d.DeviceId == _services.AudioEngine.SelectedDeviceId)
                         ?? AudioDevices.FirstOrDefault(d => d.IsDefault)
                         ?? AudioDevices.FirstOrDefault();
    }

    public async Task<bool> ApplyAudioOutputAsync()
    {
        var mode = IsExclusiveMode ? WasapiOutputMode.ExclusiveBitPerfect : WasapiOutputMode.Shared;
        var device = SelectedDevice;
        _services.PlaybackStore.OutputChanging();
        var engine = _services.AudioEngine;
        var ok = false;
        try { ok = await engine.ConfigureOutputAsync(device?.DeviceId, mode, AutoSampleRateSwitch); }
        catch (Exception ex) { TrackFerry.CoreBridge.Diagnostics.DiagLog.W("播放", "切换输出设备失败", ex); }
        StatusFeedback = ok
            ? $"已切换至 WASAPI {(mode == WasapiOutputMode.ExclusiveBitPerfect ? "独占" : "共享")}模式 · {device?.FriendlyName ?? "默认设备"}"
            : "无法切换音频输出，请检查设备连接和占用情况";
        return ok;
    }
}
