using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Pages;

/// <summary>音乐和 MV 文件夹共用。等目录时改过路径，就只更新目录列表。</summary>
internal sealed class FolderPickerPath(
    Func<string, Task<(MusicFolderBrowse? Folder, string Error)>> browse, Action<string> fill)
{
    private int _edits;
    public void Edited() => _edits++;

    public async Task<(MusicFolderBrowse? Folder, string Error)> OpenAsync(string dir)
    {
        if (dir.Length > 0) fill(dir); // 看不了里面，仍可能已经授权，留着让人直接添加
        var before = _edits;
        var result = await browse(dir);
        if (_edits == before && result.Folder is { } folder) fill(folder.Dir);
        return result;
    }
}
