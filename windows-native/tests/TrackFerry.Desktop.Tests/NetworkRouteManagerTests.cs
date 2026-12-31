using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class NetworkRouteManagerTests
{
    [Fact]
    public async Task EvaluateRoute_PrefersLanWhenReachableAndServerIdMatches()
    {
        var manager = new NetworkRouteManager((url, _, _) =>
        {
            if (url.StartsWith("http://192.168", StringComparison.Ordinal))
            {
                return Task.FromResult(new PingProbeResult(true, "srv-home-01", "2.4.0", 6));
            }
            return Task.FromResult(new PingProbeResult(true, "srv-home-01", "2.4.0", 48));
        });

        manager.Configure(new ServerEndpointConfig(
            "srv-home-01", "Home NAS", "http://192.168.50.10:18561", "https://music.example.com", "tok"));

        var route = await manager.EvaluateRouteAsync();
        Assert.Equal(NetworkRouteKind.LanDirect, route);
        Assert.Equal(AudioQuality.Original, manager.ResolveEffectiveQuality());
    }

    [Fact]
    public async Task EvaluateRoute_RejectsMismatchedLanServerId_AndFallsBackToWanHttps()
    {
        var manager = new NetworkRouteManager((url, _, _) =>
        {
            if (url.StartsWith("http://192.168", StringComparison.Ordinal))
            {
                // 局域网同 IP 指向了另一台不同 server_id 的实例，必须拦截防串服
                return Task.FromResult(new PingProbeResult(true, "srv-wrong-99", "2.4.0", 5));
            }
            return Task.FromResult(new PingProbeResult(true, "srv-home-01", "2.4.0", 55));
        });

        manager.Configure(new ServerEndpointConfig(
            "srv-home-01", "Home NAS", "http://192.168.50.10:18561", "https://music.example.com", "tok",
            LanQuality: AudioQuality.Original,
            WanQuality: AudioQuality.Standard192));

        var route = await manager.EvaluateRouteAsync();
        Assert.Equal(NetworkRouteKind.WanHttps, route);
        Assert.Equal(AudioQuality.Standard192, manager.ResolveEffectiveQuality());
    }

    private static ServerEndpointConfig Mine() => new("srv", "NAS", "http://192.168.1.10:18561", "https://mine.example.com", "tok");

    [Fact]
    public void ServerAddresses_EmptyAwayKeepsMine_OnlyRemovedIsCleared()
    {
        Assert.Equal(Mine(), new ServerAddresses("", "", Array.Empty<string>()).MergeInto(Mine()));
        Assert.Equal(Mine(), new ServerAddresses("", "", new[] { "https://other.example.com" }).MergeInto(Mine()));
        Assert.Equal("", new ServerAddresses("", "", new[] { "https://mine.example.com" }).MergeInto(Mine()).WanUrl);
        Assert.Equal("https://new.example.com", new ServerAddresses("", "https://new.example.com", Array.Empty<string>()).MergeInto(Mine()).WanUrl);
    }

    [Fact]
    public async Task ServerAddresses_HomeChangesOnlyAfterItAnswersAsTheSameServer()
    {
        var next = new ServerAddresses("http://10.0.0.2:18561", "", Array.Empty<string>());
        Assert.Equal(Mine().LanUrl, next.MergeInto(Mine()).LanUrl);
        Assert.Equal(next.Home, next.MergeInto(Mine() with { LanUrl = "" }).LanUrl);

        var manager = new NetworkRouteManager((_, _, _) => Task.FromResult(new PingProbeResult(true, "srv", "2.4.0", 5)));
        Assert.True(await manager.ReachesAsync(next.Home, "srv"));
        Assert.False(await manager.ReachesAsync(next.Home, "another"));
    }

    [Fact]
    public async Task LateProbeCannotOverrideNewerRouteOrExitSandbox()
    {
        var slow = new TaskCompletionSource<PingProbeResult>(TaskCreationOptions.RunContinuationsAsynchronously);
        var manager = new NetworkRouteManager((url, _, _) => url == Mine().LanUrl
            ? slow.Task : Task.FromResult(new PingProbeResult(true, "srv", null, 50, 2)));
        manager.Configure(Mine());
        var first = manager.EvaluateRouteAsync();
        await manager.EvaluateRouteAsync(forceWan: true);
        slow.SetResult(new(true, "srv", null, 1));
        await first;
        Assert.Equal(Mine().WanUrl, manager.ActiveBaseUrl);
        Assert.Equal(2, manager.MinClientProtocol);

        slow = new(TaskCreationOptions.RunContinuationsAsynchronously);
        var next = manager.EvaluateRouteAsync();
        manager.EnterSandboxOfflineMode();
        slow.SetResult(new(true, "srv", null, 1));
        await next;
        Assert.Equal(NetworkRouteKind.SandboxOffline, manager.CurrentRoute);
        Assert.Empty(manager.ActiveBaseUrl);
    }

    [Fact]
    public async Task CancelledRecheckKeepsWorkingRouteAndDoesNotTryFallback()
    {
        var calls = 0;
        using var cancel = new CancellationTokenSource();
        var manager = new NetworkRouteManager((_, _, ct) =>
        {
            if (++calls == 1) return Task.FromResult(new PingProbeResult(true, "srv", null, 10));
            cancel.Cancel();
            return Task.FromCanceled<PingProbeResult>(ct);
        });
        manager.Configure(Mine());
        await manager.EvaluateRouteAsync();
        await manager.EvaluateRouteAsync(ct: cancel.Token);
        Assert.Equal(2, calls);
        Assert.Equal(Mine().LanUrl, manager.ActiveBaseUrl);
    }

    [Fact]
    public async Task TryingAnotherServerOnlyReplacesConnectionWhenAccepted()
    {
        var manager = new NetworkRouteManager((url, _, _) =>
            Task.FromResult(new PingProbeResult(true, url == Mine().LanUrl ? "srv" : "new", null, 4)));
        manager.Configure(Mine());
        await manager.EvaluateRouteAsync();
        var changes = 0;
        manager.RouteChanged += (_, _) => changes++;
        var other = Mine() with { LanUrl = "http://other.example.com", ServerId = "new", DeviceToken = null };
        var probe = await manager.ProbeAsync(other);
        Assert.Equal(Mine(), manager.CurrentConfig);
        Assert.Equal(Mine().LanUrl, manager.ActiveBaseUrl);
        Assert.Equal(0, changes);
        manager.Configure(other, probe);
        Assert.Equal(other.LanUrl, manager.ActiveBaseUrl);
        Assert.Equal(1, changes);
    }
}
