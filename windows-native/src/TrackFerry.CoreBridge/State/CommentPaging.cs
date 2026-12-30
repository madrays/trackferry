using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

/// <summary>同一列表只读一页。换歌、切换排序或收起抽屉时废弃在途请求。</summary>
public sealed class CommentPaging
{
    private int _version;
    public bool Loading { get; private set; }
    public int Offset { get; private set; }
    public bool HasMore { get; private set; }
    public string? Error { get; private set; }

    public void Reset()
    {
        ++_version;
        Loading = HasMore = false;
        Offset = 0;
        Error = null;
    }

    public int? Begin()
    {
        if (Loading) return null;
        Loading = true;
        Error = null;
        return ++_version;
    }

    public bool Complete(int version, CommentPage page)
    {
        if (!Loading || version != _version) return false;
        Loading = false;
        if (page.Failed)
        {
            Error = page.FailureReason ?? "未收到评论，请检查网络连接";
            return true;
        }
        // 旧服务端没给游标时按本页条数前进。明确返回原游标或空页时不再重复请求。
        var next = page.NextOffset ?? (long)Offset + page.Items.Count;
        HasMore = page.HasMore && next > Offset && next <= int.MaxValue;
        if (next > Offset && next <= int.MaxValue) Offset = (int)next;
        return true;
    }
}
