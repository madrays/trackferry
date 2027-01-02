using System.Security.Cryptography;
using System.Text;

namespace TrackFerry.CoreBridge.Data;

public sealed class LocalAvatars(string root)
{
    private string PathFor(string scope)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(scope);
        var hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(scope)));
        return Path.Combine(root, "avatars", hash + ".jpg");
    }

    public byte[]? Read(string scope)
    {
        if (scope.Length == 0) return null;
        var file = new FileInfo(PathFor(scope));
        return file.Exists && file.Length is > 0 and <= 1048576 ? File.ReadAllBytes(file.FullName) : null;
    }

    public void Set(string scope, byte[]? picture)
    {
        var path = PathFor(scope);
        if (picture == null)
        {
            if (File.Exists(path)) File.Delete(path);
            return;
        }
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        File.WriteAllBytes(path + ".tmp", picture);
        File.Move(path + ".tmp", path, overwrite: true);
    }
}
