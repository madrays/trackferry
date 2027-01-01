using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    private readonly DispatcherTimer _sleepDisplayTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private bool _sleepDisplayVisible;
    private MenuFlyout? _sleepMenu;
    private Action? _renderSleepMenu;

    private void AttachSleepTimer()
    {
        _sleepDisplayTimer.Tick += (_, _) => RefreshSleepTimer(force: false);
        _services.PlaybackStore.PropertyChanged += OnSleepOutputChanged;
        _services.RepositoryModeChanged += OnSleepIdentityChanged;
        Activated += (_, e) =>
        {
            if (e.WindowActivationState != WindowActivationState.Deactivated) RefreshSleepTimer();
        };
        Closed += (_, _) =>
        {
            _sleepDisplayVisible = false;
            _sleepDisplayTimer.Stop();
            CloseSleepMenu();
            _services.PlaybackStore.PropertyChanged -= OnSleepOutputChanged;
            _services.RepositoryModeChanged -= OnSleepIdentityChanged;
        };
        UpdateSleepTimerVisibility();
    }

    private void OnSleepOutputChanged(object? sender, PropertyChangedEventArgs e)
    {
        if (e.PropertyName == nameof(PlaybackStore.ActiveOutputTarget)) OnSleepIdentityChanged(sender, e);
    }

    private void OnSleepIdentityChanged(object? sender, EventArgs e)
    {
        void Refresh()
        {
            CloseSleepMenu();
            RefreshSleepTimer();
        }
        if (DispatcherQueue.HasThreadAccess) Refresh();
        else DispatcherQueue.TryEnqueue(Refresh);
    }

    internal void UpdateSleepTimerVisibility()
    {
        if (!_services.CanShowSleepTimer)
        {
            _sleepDisplayVisible = false;
            _sleepDisplayTimer.Stop();
            CloseSleepMenu();
        }
        else if (!_sleepDisplayVisible)
        {
            _sleepDisplayVisible = true;
            _sleepDisplayTimer.Start();
            RefreshSleepTimer();
        }
    }

    private bool CanShowSpeakerSleep => !_services.IsSandboxMode && _services.CanUseHomeControl &&
        _services.LiveApiClient is { HomeControlAllowed: true } && _services.PlaybackStore.CanReadSpeakerSleep;

    internal async void RefreshSleepTimer(bool force = true)
    {
        if (!_services.CanShowSleepTimer || !_sleepDisplayVisible) return;
        var refresh = CanShowSpeakerSleep ? _services.PlaybackStore.RefreshSpeakerSleepAsync(force) : Task.CompletedTask;
        RenderSleepTimer();
        await refresh;
        if (_services.CanShowSleepTimer && _sleepDisplayVisible) RenderSleepTimer();
    }

    private void RenderSleepTimer()
    {
        var store = _services.PlaybackStore;
        var target = store.ActiveOutputTarget;
        var remaining = CanShowSpeakerSleep ? store.SpeakerSleepRemaining : null;
        var clientTarget = target.Kind != OutputTargetKind.XiaoAiSpeaker ? store.NonSpeakerClientSleepTarget :
            CanShowSpeakerSleep && store.SpeakerSleep?.Result == SpeakerSleepResult.Unsupported ? target : null;
        var clientLeft = clientTarget is null ? null : store.ClientSleepRemainingFor(clientTarget);
        var label = CanShowSpeakerSleep ? store.SpeakerSleep?.Timer?.Phase switch
        {
            SpeakerSleepPhase.Stopping => "暂停中",
            SpeakerSleepPhase.Failed => "失败",
            _ => ""
        } : "";
        if (label.Length == 0)
        {
            label = clientTarget is not null && store.ClientPauseAtEndFor(clientTarget) ? "本首" :
                (remaining ?? clientLeft) is { } left ? (left > TimeSpan.Zero ? $"{Math.Ceiling(left.TotalMinutes):0}m" : "确认中") : "";
        }
        if (BarTimerLabel.Text != label) BarTimerLabel.Text = label;
        var visibility = label.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        if (BarTimerLabel.Visibility != visibility) BarTimerLabel.Visibility = visibility;
        var tip = label.Length == 0 && !CanShowSpeakerSleep ? "睡眠定时" : $"睡眠定时 · {clientTarget?.Name ?? target.Name}";
        if (AutomationProperties.GetName(BarTimerBtn) != tip) AutomationProperties.SetName(BarTimerBtn, tip);
        if (!Equals(ToolTipService.GetToolTip(BarTimerBtn), tip)) ToolTipService.SetToolTip(BarTimerBtn, tip);
        _renderSleepMenu?.Invoke();
    }

    private void CloseSleepMenu()
    {
        var menu = _sleepMenu;
        _sleepMenu = null;
        _renderSleepMenu = null;
        menu?.Hide();
    }

    private void OnOpenSleepTimerMenuClick(object sender, RoutedEventArgs e) => OpenSleepTimerMenu(BarTimerBtn);

    internal void OpenSleepTimerMenu(FrameworkElement anchor)
    {
        CloseSleepMenu();
        var store = _services.PlaybackStore;
        var target = store.ActiveOutputTarget;
        var scope = _services.SearchScope;
        bool local = target.Kind == OutputTargetKind.LocalDesktop;
        bool speaker = target.Kind == OutputTargetKind.XiaoAiSpeaker;
        bool StillSelected() => scope == _services.SearchScope && store.ActiveOutputTarget.Kind == target.Kind &&
            store.ActiveOutputTarget.Id == target.Id;

        var flyout = new MenuFlyout();
        _sleepMenu = flyout;
        flyout.Closed += (_, _) =>
        {
            if (_sleepMenu != flyout) return;
            _sleepMenu = null;
            _renderSleepMenu = null;
        };
        var status = new MenuFlyoutItem { IsEnabled = false };
        if (speaker) flyout.Items.Add(status);
        var finish = new MenuFlyoutItem
        {
            Text = local ? "播完这首暂停" : "设备不支持精确曲终暂停",
            IsEnabled = local && store.CurrentTrack != null && _services.Mv.Show == null
        };
        var current = store.CurrentTrack;
        finish.Click += (_, _) =>
        {
            if (StillSelected() && ReferenceEquals(current, store.CurrentTrack) && store.PauseAfterCurrent())
                ShowToast("本机播完这首暂停");
        };
        flyout.Items.Add(finish);

        var nonSpeakerPlan = store.NonSpeakerClientSleepTarget;
        SpeakerSleepReply? menuPlan = null;
        const string changedHint = "音箱定时已变化，请重新打开菜单核对";
        async Task ChangeAsync(int minutes)
        {
            if (!StillSelected()) return;
            if (!speaker)
            {
                if (!local && !_services.CanUseHomeControl) return;
                if (minutes == 0)
                {
                    if (nonSpeakerPlan is not null) store.CancelClientSleepFor(nonSpeakerPlan);
                }
                else store.ScheduleSleep(target, DateTimeOffset.UtcNow.AddMinutes(minutes));
                RenderSleepTimer();
                return;
            }
            if (!CanShowSpeakerSleep || menuPlan is not { } expected) return;
            if (!ReferenceEquals(expected, store.SpeakerSleep))
            {
                ShowToast(changedHint, ToastKind.Error);
                return;
            }
            var change = store.ChangeSpeakerSleepAsync(target, minutes, expected);
            RenderSleepTimer();
            var result = await change;
            if (!StillSelected() || !CanShowSpeakerSleep || result is null) return;
            RenderSleepTimer();
            if (result == SpeakerSleepResult.Ok)
                ShowToast(minutes == 0 ? "已取消音箱定时" : expected.Result == SpeakerSleepResult.Unsupported
                    ? "本机将尝试暂停音箱，请保持连接" : $"已为「{target.Name}」设置服务端定时");
            else
            {
                ShowToast(result == SpeakerSleepResult.Unconfirmed
                    ? "未确认操作成功，正在重新读取音箱定时" : SpeakerSleepHint(result.Value), ToastKind.Error);
                RefreshSleepTimer();
            }
        }

        var choices = new List<MenuFlyoutItem>();
        foreach (var mins in new[] { 15, 30, 45, 60 })
        {
            var item = new MenuFlyoutItem { Text = speaker ? $"{mins} 分钟后暂停" : $"{mins} 分钟后暂停 · {target.Name}" };
            item.Click += async (_, _) => await ChangeAsync(mins);
            choices.Add(item);
            flyout.Items.Add(item);
        }
        var cancel = new MenuFlyoutItem { Text = $"取消暂停计划 · {(speaker ? target.Name : nonSpeakerPlan?.Name)}" };
        if (speaker || nonSpeakerPlan is not null)
        {
            flyout.Items.Add(new MenuFlyoutSeparator());
            cancel.Click += async (_, _) => await ChangeAsync(0);
            flyout.Items.Add(cancel);
        }
        _renderSleepMenu = () =>
        {
            var displayed = CanShowSpeakerSleep && StillSelected() ? store.SpeakerSleep : null;
            if (displayed?.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.Unsupported)
                menuPlan ??= displayed;
            var canChange = StillSelected() && (local || !speaker && _services.CanUseHomeControl ||
                speaker && CanShowSpeakerSleep && menuPlan is { } plan && store.CanChangeSpeakerSleep(target, 15, plan));
            foreach (var item in choices) item.IsEnabled = canChange;
            cancel.IsEnabled = canChange && (speaker ? store.CanChangeSpeakerSleep(target, 0, menuPlan!) :
                nonSpeakerPlan is not null && (store.ClientSleepRemainingFor(nonSpeakerPlan) != null || store.ClientPauseAtEndFor(nonSpeakerPlan)));
            if (!speaker) return;
            var detail = SpeakerSleepMenuDetail(store, target, displayed);
            if (menuPlan != null && !ReferenceEquals(menuPlan, displayed) &&
                displayed?.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.Unsupported)
                detail = $"{changedHint} · {detail}";
            var title = $"{target.Name} · {detail}";
            if (status.Text != title) status.Text = title;
        };
        _renderSleepMenu();
        flyout.ShowAt(anchor);
        if (speaker) RefreshSleepTimer();
    }

    private string SpeakerSleepMenuDetail(PlaybackStore store, OutputTarget target, SpeakerSleepReply? reply)
    {
        if (reply is null) return CanShowSpeakerSleep ? "正在读取" : "音箱定时不可用";
        if (reply.Result == SpeakerSleepResult.Unsupported)
        {
            if (!target.CanTakeOverSpeaker) return "音箱未接管";
            return store.ClientSleepRemainingFor(target) is { } left
                ? $"旧服务端 · 本机剩余 {RemainingText(left)}，请保持连接" : "旧服务端 · 请保持 Windows 连接";
        }
        return reply.Timer is { } timer ? timer.Phase switch
        {
            SpeakerSleepPhase.Active => store.SpeakerSleepRemaining is { } left && left > TimeSpan.Zero
                ? $"服务端剩余 {RemainingText(left)}" : "等待服务端确认暂停",
            SpeakerSleepPhase.Stopping => "服务端正在暂停",
            SpeakerSleepPhase.Failed => string.IsNullOrWhiteSpace(timer.Message) ? "服务端未能暂停音箱" : timer.Message,
            _ => "服务端定时未开启"
        } : SpeakerSleepHint(reply.Result);
    }

    private static string RemainingText(TimeSpan left)
    {
        var seconds = Math.Max(0, (int)Math.Ceiling(left.TotalSeconds));
        return $"{seconds / 60}:{seconds % 60:00}";
    }

    private static string SpeakerSleepHint(SpeakerSleepResult result) => result switch
    {
        SpeakerSleepResult.Conflict => "音箱定时已变化，请核对后再操作",
        SpeakerSleepResult.DeviceOff => "音箱未接管或不允许接管",
        SpeakerSleepResult.NoDevice => "服务端没有这台音箱",
        SpeakerSleepResult.Forbidden => "当前无权控制音箱",
        _ => "未能确认音箱定时，请重读后再操作"
    };
}
