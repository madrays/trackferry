using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.Json;
using TrackFerry.CoreBridge.Native;

var dir = Environment.GetEnvironmentVariable("TF_PERF_FIXTURE") ?? throw new ArgumentException();
var library = NativeLibrary.Load(Path.GetFullPath(args[0]));
NativeLibrary.SetDllImportResolver(typeof(TfCoreNative).Assembly, (name, _, _) => name == "tf_core" ? library : IntPtr.Zero);
var result = new Dictionary<string, double>();
var clock = Stopwatch.StartNew();
using var mirror = new SafeTfLibraryHandle(TfCoreNative.tf_library_open(Path.Combine(dir, "pages.sqlite")));
if (mirror.IsInvalid) throw new InvalidDataException();
result["windows.open"] = clock.Elapsed.TotalMilliseconds;

void Measure(string key, object command)
{
    clock.Restart();
    var raw = TfCoreNative.ConsumeJsonString(TfCoreNative.tf_library_call(mirror, JsonSerializer.Serialize(command)));
    using var json = JsonDocument.Parse(raw);
    if (!json.RootElement.GetProperty("ok").GetBoolean()) throw new InvalidDataException();
    result["windows." + key] = clock.Elapsed.TotalMilliseconds;
}

Measure("page", new { op = "page", kind = "tracks", limit = 50 });
Measure("artist", new { op = "artist_tracks", name = "林舟0000" });
Measure("search", new { op = "search", query = "海", limit = 200 });
Measure("folders", new { op = "folder_tree" });
File.WriteAllText(Path.Combine(dir, "windows.json"), JsonSerializer.Serialize(result));
