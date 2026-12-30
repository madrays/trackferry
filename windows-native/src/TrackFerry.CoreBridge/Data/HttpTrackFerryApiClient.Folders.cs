using System.Net.Http.Headers;
using System.Text.Json;
using TrackFerry.CoreBridge.Mv;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class HttpTrackFerryApiClient
{
    /// <summary>独立视频没有歌曲地址。每次分段读取都使用当前线路和登录状态。</summary>
    public MvFile OpenFolderVideo(long id) => new(async (from, tag, ct) =>
    {
        var (request, sent) = CreateRequest(HttpMethod.Get, Url($"/api/client/v1/mv/video/{id}/stream"));
        using (request)
        {
            request.Headers.Range = new RangeHeaderValue(from, null);
            if (tag.Length > 0) request.Headers.TryAddWithoutValidation("If-Range", tag);
            var response = await _sseHttp.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            CheckTokenRejection(response, sent);
            return response;
        }
    });

    // 大目录仍是一份 JSON，第一批歌曲之前是目录信息和全部视频。只把首批交给界面预览，
    // 后续按完整歌曲计数。收齐并解析成功后才返回整份数据，截断的响应不能用于连播。
    private async Task<JsonDocument> ReadFolderBatchesAsync(HttpContent content, Action<JsonElement?, int> report,
        CancellationTokenSource idle)
    {
        using var stream = await content.ReadAsStreamAsync(idle.Token).ConfigureAwait(false);
        var buffer = new byte[64 * 1024];
        var used = 0;
        var batches = new FolderBatches(report);
        while (true)
        {
            if (buffer.Length == used) Array.Resize(ref buffer, checked(used * 2));
            idle.CancelAfter(_http.Timeout);
            var read = await stream.ReadAsync(buffer.AsMemory(used), idle.Token).ConfigureAwait(false);
            if (read == 0) break;
            used += read;
            batches.Scan(buffer.AsSpan(0, used));
        }
        return JsonDocument.Parse(buffer.AsMemory(0, used));
    }

    private sealed class FolderBatches(Action<JsonElement?, int> report)
    {
        private JsonReaderState _state;
        private int _offset, _count;
        private bool _tracksProperty, _inTracks;

        public void Scan(ReadOnlySpan<byte> data)
        {
            var reader = new Utf8JsonReader(data[_offset..], isFinalBlock: false, _state);
            while (reader.Read())
            {
                if (reader.CurrentDepth == 1)
                {
                    _inTracks = _tracksProperty && reader.TokenType == JsonTokenType.StartArray;
                    _tracksProperty = reader.TokenType == JsonTokenType.PropertyName && reader.ValueTextEquals("tracks"u8);
                }
                if (!_inTracks || reader.CurrentDepth != 2 || reader.TokenType != JsonTokenType.EndObject) continue;
                if (++_count == 256)
                {
                    // 只在一个完整对象后截取，不能按逗号、换行或网络分段切 JSON。
                    var end = _offset + (int)reader.BytesConsumed;
                    var first = new byte[end + 2];
                    data[..end].CopyTo(first);
                    "]}"u8.CopyTo(first.AsSpan(end));
                    using var preview = JsonDocument.Parse(first);
                    if (preview.RootElement.TryGetProperty("folder", out var folder) && GetInt(folder, "direct_tracks") > _count)
                        report(preview.RootElement, _count);
                }
                else if (_count % 1024 == 0) report(null, _count);
            }
            _state = reader.CurrentState;
            _offset += (int)reader.BytesConsumed;
        }
    }
}
