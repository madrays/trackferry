using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public class SettingsAccessTests
{
    [Fact]
    public void LocalPlayerKeepsPersonalItemsEvenWhenAnAdminRowIsMovedBetweenThem()
    {
        var me = ClientMeInfo.DefaultAdmin with { ExperienceMode = "local_player", CanChangeMode = true };
        var access = new SettingsAccess(me, true, true, true, false);
        string[] device = ["me", "brand", "local-cache", "automation-push", "appearance", "password"];
        string[] playback = ["quality", "cast-format", "preload", "playing", "desktop-lyrics", "experience"];
        string[] personal = ["me", "local-cache", "appearance", "password", "quality", "preload", "desktop-lyrics", "experience"];
        Assert.Equal(personal, device.Concat(playback).Where(access.Allows));
        var moved = device.Except(["local-cache"]).Reverse().Concat(playback.Append("local-cache"));
        Assert.Equal(personal.Order(), moved.Where(access.Allows).Order());
        Assert.DoesNotContain(new[] { "alarms", "family", "diagnostics", "xiaomi", "ops-storage", "update-proxy", "unknown" }, access.Allows);
        Assert.False(SettingsAccess.SamePermissions(ClientMeInfo.DefaultAdmin, me));
    }

    [Fact]
    public void ReplyBelongsToTheSameAccountServerAndPermissions()
    {
        var me = ClientMeInfo.DefaultAdmin with { ServerId = "demo" };
        var access = new SettingsAccess(me, true, true, true, false);
        Assert.False(access.Matches(me with { User = me.User with { Id = 2 } }));
        Assert.False(access.Matches(me with { ServerId = "new" }));
        Assert.False(access.Matches(me with { ExperienceMode = "local_player" }));
        Assert.False(access.Matches(me with { Can = me.Can with { Settings = false } }));
        Assert.True(access.Matches(me with { Can = me.Can with { AlarmDevices = new List<string>() } }));
    }

    [Fact]
    public void AlarmOnlyGrantIsPerDeviceAndChangesInvalidateThePage()
    {
        var member = ClientMeInfo.DefaultAdmin with
        {
            User = new(2, "member", "", "member"), Can = new(false, false, ["one"], "none")
        };
        var access = new SettingsAccess(member, true, false, member.Can.CanManageAnyAlarm, false);
        Assert.True(access.Allows("alarms"));
        Assert.True(access.Allows("diagnostics"));
        Assert.False(access.Allows("speakers"));
        Assert.False(access.Family);
        Assert.True(member.Can.CanManageSpeakerAlarm("one"));
        Assert.False(member.Can.CanManageSpeakerAlarm("two"));
        Assert.False(SettingsAccess.SamePermissions(member, member with { Can = member.Can with { AlarmDevices = ["two"] } }));
        Assert.True(SettingsAccess.SamePermissions(member, member with { Can = member.Can with { AlarmDevices = ["one"] } }));
        Assert.False((access with { Alarms = false }).Allows("alarms"));
    }
}
