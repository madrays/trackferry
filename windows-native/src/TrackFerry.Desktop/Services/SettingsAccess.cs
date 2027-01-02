using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Services;

/// <summary>页面、快捷入口和搜索按同一身份筛选。未列出的项目不自动开放。</summary>
internal readonly record struct SettingsAccess(ClientMeInfo User, bool Home, bool Admin, bool Alarms, bool Demo)
{
    public bool Manage => Home && !User.IsLocalPlayer && Admin;
    public bool Family => Manage && User.User.IsAdmin && !Demo;

    public bool Allows(string key) => key switch
    {
        "quality" or "output" or "eq" or "preload" or "local-cache" or "timer" or "lyrics" or
        "desktop-lyrics" or "members" or "me" or "appearance" or "about" or "partners" => true,
        "password" => User.ExperienceMode != "unconfirmed",
        "experience" => User.CanChangeMode,
        "connection" or "say" or "announce" or "diagnostics" => Home && !User.IsLocalPlayer,
        "alarms" => Home && !User.IsLocalPlayer && Alarms,
        "account-family" or "family" => Family,
        "library-sources" or "folder" or "folders-view" or "sync" or "order" or "lists" or "mv" or
        "cast-format" or "online-quality" or "playing" or "xiaomi" or "address" or "speakers" or
        "stereo" or "speaker-voice" or "ai" or "flow" or "sources" or "servers" or "acquire" or
        "comments" or "brand" or "tv" or "automation-push" or "ops-storage" or "update" or "update-proxy" => Manage,
        _ => false
    };

    public bool Matches(ClientMeInfo current) =>
        User.User.Id == current.User.Id && User.ServerId == current.ServerId && SamePermissions(User, current);

    public static bool SamePermissions(ClientMeInfo before, ClientMeInfo after) =>
        before.ExperienceMode == after.ExperienceMode && before.CanChangeMode == after.CanChangeMode &&
        before.User.IsAdmin == after.User.IsAdmin && before.Can.Settings == after.Can.Settings &&
        before.Can.AllAlarmDevices == after.Can.AllAlarmDevices &&
        before.Can.AlarmDevices.SequenceEqual(after.Can.AlarmDevices);
}
