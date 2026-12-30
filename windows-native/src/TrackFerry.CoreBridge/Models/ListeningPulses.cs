using System.Text.Json;

namespace TrackFerry.CoreBridge.Models;

// hello 是完整快照。后续 pulse 只更新一台，不能从在线状态推断是否正在监听。
public sealed class ListeningPulses
{
    private readonly Dictionary<string, (string Name, string State, long At)> _devices = new();
    private bool _connected;
    public event Action? Changed;

    public void Disconnect()
    {
        lock (_devices) { _devices.Clear(); _connected = false; }
        Changed?.Invoke();
    }

    public void Receive(JsonElement data, bool hello)
    {
        lock (_devices)
        {
            _connected = true;
            if (hello)
            {
                _devices.Clear();
                if (data.TryGetProperty("pulses", out var pulses) && pulses.ValueKind == JsonValueKind.Object)
                    foreach (var pulse in pulses.EnumerateObject()) Set(pulse.Value, pulse.Name);
            }
            else Set(data, "");
        }
        Changed?.Invoke();
    }

    private void Set(JsonElement row, string fallback)
    {
        if (row.ValueKind != JsonValueKind.Object) return;
        string Field(string key) => row.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString() ?? "" : "";
        var id = Field("device_id");
        if (id.Length == 0) id = fallback;
        var at = row.TryGetProperty("at_ms", out var when) && when.ValueKind == JsonValueKind.Number && when.TryGetInt64(out var ms) ? ms : 0;
        if (id.Length == 0 || at > 0 && _devices.TryGetValue(id, out var old) && old.At > at) return;
        _devices[id] = (Field("name"), Field("state"), at);
    }

    public string[]? Listening(string deviceId, IReadOnlyDictionary<string, string>? members)
    {
        lock (_devices)
        {
            if (!_connected) return null;
            return _devices.Where(x => x.Value.State == "listening" && (deviceId.Length == 0 || deviceId == x.Key)
                && (members == null || members.ContainsKey(x.Key)))
                .Select(x => members?.GetValueOrDefault(x.Key) ?? x.Value.Name).ToArray();
        }
    }
}
