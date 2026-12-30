using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Pages;

public sealed partial class SpeakersPage
{
    private readonly DispatcherTimer _alarmTimer = new() { Interval = TimeSpan.FromSeconds(4) };
    private CancellationTokenSource? _alarmLife;
    private CancellationTokenSource? _preview;
    private int _alarmRead;
    private bool _alarmPolling;
    private bool _alarmActing;
    private ITrackFerryApiClient? _alarmOwner;
    private IReadOnlyList<SpeakerAlarm>? _displayedAlarms;

    private void ConfigureAlarmRefresh()
    {
        AlarmHourBox.TextChanged += (_, _) => SchedulePreview();
        AlarmMinBox.TextChanged += (_, _) => SchedulePreview();
        AlarmRepeatCombo.SelectionChanged += (_, _) => SchedulePreview();
        foreach (var day in new[] { DaySunCheck, DayMonCheck, DayTueCheck, DayWedCheck, DayThuCheck, DayFriCheck, DaySatCheck })
        {
            day.Checked += (_, _) => SchedulePreview();
            day.Unchecked += (_, _) => SchedulePreview();
        }
        _alarmTimer.Tick += async (_, _) =>
        {
            if (_alarmPolling || _alarmActing || _savingAlarm || !IsLoaded || _activeTab != "alarms" ||
                XamlRoot?.IsHostVisible != true || !_services.CanUseHomeControl) return;
            _alarmPolling = true;
            try { await RenderAlarmsAsync(); }
            finally { _alarmPolling = false; }
        };
        Loaded += (_, _) => _services.RepositoryModeChanged += AlarmServerChanged;
        Unloaded += (_, _) =>
        {
            _services.RepositoryModeChanged -= AlarmServerChanged;
            SetAlarmRefresh(false);
        };
    }

    private void AlarmServerChanged(object? sender, EventArgs e) => DispatcherQueue.TryEnqueue(() =>
    {
        if (!IsLoaded) return;
        SetAlarmRefresh(false);
        AlarmsListStack.Children.Clear();
        _displayedAlarms = null;
        _alarmOwner = null;
        if (!_services.CanUseHomeControl) return;
        ResetAlarmForm();
        SetAlarmRefresh(_activeTab == "alarms");
        _ = RefreshAllAsync();
    });

    private void SetAlarmRefresh(bool active)
    {
        if (!active)
        {
            _alarmTimer.Stop();
            _displayedAlarms = null;
            _alarmRead++;
            _preview?.Cancel();
            _alarmLife?.Cancel();
            _alarmLife?.Dispose();
            _alarmLife = null;
            return;
        }
        if (!IsLoaded || !_services.CanUseHomeControl || _alarmLife != null) return;
        _displayedAlarms = null;
        _alarmLife = new();
        _alarmTimer.Start();
        _ = RenderAlarmsAsync();
        SchedulePreview();
    }

    private bool ReadSchedule(out int hour, out int minute, out string kind, out int mask)
    {
        var repeat = (AlarmRepeatCombo.SelectedItem as ComboBoxItem)?.Tag as string ?? "cn_workday";
        kind = repeat == "daily" ? "weekdays" : repeat;
        mask = repeat == "daily" ? 127 : ComputeWeekdaysMask();
        if (kind != "weekdays" && mask == 0) mask = 0b0111110;
        var h = int.TryParse(AlarmHourBox.Text, out hour);
        var m = int.TryParse(AlarmMinBox.Text, out minute);
        return h && m && hour is >= 0 and < 24 && minute is >= 0 and < 60 && mask != 0;
    }

    private void OnPreviewAlarm(object sender, RoutedEventArgs e) => SchedulePreview(immediate: true);

    private async void SchedulePreview(bool immediate = false)
    {
        _preview?.Cancel();
        if (_alarmLife == null || !IsLoaded || _activeTab != "alarms") return;
        if (!ReadSchedule(out var hour, out var minute, out var kind, out var mask))
        {
            AlarmPreviewText.Text = "请检查时间和重复日";
            return;
        }
        if (_services.LiveApiClient is not { } client || !_services.CanUseHomeControl)
        {
            AlarmPreviewText.Text = "连接服务器后可预览";
            return;
        }
        using var pending = _preview = CancellationTokenSource.CreateLinkedTokenSource(_alarmLife.Token);
        AlarmPreviewText.Text = "正在读取预计响铃时间…";
        try
        {
            if (!immediate) await Task.Delay(350, pending.Token);
            var result = await client.PreviewAlarmAsync(hour, minute, kind, mask, pending.Token);
            if (_preview == pending && !pending.IsCancellationRequested && client == _services.LiveApiClient)
                AlarmPreviewText.Text = result.Ok ? result.Message : "暂时无法预览，可稍后重试";
        }
        catch (OperationCanceledException) { }
        catch (Exception) { if (_preview == pending && !pending.IsCancellationRequested) AlarmPreviewText.Text = "预览失败，请重试"; }
        finally { if (_preview == pending) _preview = null; }
    }
}
