namespace TrackFerry.CoreBridge.State;

public static class PlaybackArchiveFiles
{
    public static string? OrderPath(string manifest, string? id) =>
        Guid.TryParseExact(id, "N", out _) ? manifest + "." + id + ".sqlite3" : null;

    // 自动存档与手动存档有共同前缀。只清理直属于这一份清单的旧顺序表。
    public static void CleanOrders(string manifest, string? keep = null)
    {
        var dir = Path.GetDirectoryName(manifest);
        if (dir == null || !Directory.Exists(dir)) return;
        var prefix = Path.GetFileName(manifest) + ".";
        foreach (var path in Directory.EnumerateFiles(dir, prefix + "*.sqlite3"))
        {
            var name = Path.GetFileNameWithoutExtension(path);
            if (!name.StartsWith(prefix, StringComparison.Ordinal)) continue;
            var id = name[prefix.Length..];
            if (id != keep && OrderPath(manifest, id) == path) File.Delete(path);
        }
    }
}
