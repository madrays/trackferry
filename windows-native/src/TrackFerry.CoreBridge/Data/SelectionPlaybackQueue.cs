using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

// 排序、筛选、接回的队列已经有确定顺序。后台保留这一份，界面只接收当前页。
internal sealed class SelectionPlaybackQueue : LibraryPlaybackQueue
{
    private sealed record Slot(TrackItem Track, int Rank);
    private readonly List<Slot> _rows;
    private readonly Func<bool> _current;
    private bool _disposed;
    private bool _shuffled;

    internal SelectionPlaybackQueue(IEnumerable<TrackItem> rows, Func<bool>? current = null, IReadOnlyList<int>? ranks = null)
    {
        _rows = rows.Select((t, i) => new Slot(t, ranks?[i] ?? i)).ToList();
        _current = current ?? (() => true);
        _shuffled = ranks != null;
    }

    internal int[]? OriginalRanks()
    {
        lock (_rows)
        {
            Check();
            return _shuffled ? _rows.Select(row => row.Rank).ToArray() : null;
        }
    }

    private void Check()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (!_current()) throw new InvalidDataException("曲库所属的服务器已切换");
    }

    internal override Page Read(int offset, int limit)
    {
        lock (_rows)
        {
            Check();
            return new(_rows.Count, offset, _rows.Skip(offset).Take(limit).Select(x => x.Track).ToArray());
        }
    }

    internal override Selection? Select(int index, int pageSize, int step, bool wrap, ulong? shuffleSeed)
    {
        lock (_rows)
        {
            Check();
            for (int left = _rows.Count; left > 0 && index >= 0 && index < _rows.Count; left--)
            {
                var track = _rows[index].Track;
                if (track.CanPlay && track.Id.Length > 0)
                    return new(index, Read(index / pageSize * pageSize, pageSize), track);
                if (step == 0) break;
                index += step;
                if (wrap) index = (index + _rows.Count) % _rows.Count;
            }
            return null;
        }
    }

    internal override int Insert(int index, TrackItem track)
    {
        lock (_rows)
        {
            Check();
            _rows.Insert(index, new(track, index < _rows.Count ? _rows[index].Rank : int.MaxValue));
            return _rows.Count;
        }
    }

    internal override int Move(int from, int to)
    {
        lock (_rows)
        {
            Check();
            var item = _rows[from];
            _rows.RemoveAt(from);
            _rows.Insert(to, item);
            return _rows.Count;
        }
    }

    internal override int Remove(int index)
    {
        lock (_rows)
        {
            Check();
            _rows.RemoveAt(index);
            return _rows.Count;
        }
    }

    internal override int Arrange(int index, bool shuffle)
    {
        lock (_rows)
        {
            Check();
            if (!shuffle && !_shuffled) return index;
            if (!_shuffled)
                for (int i = 0; i < _rows.Count; i++) _rows[i] = _rows[i] with { Rank = i };
            var current = index >= 0 && index < _rows.Count ? _rows[index] : null;
            if (shuffle)
            {
                if (current != null) (_rows[0], _rows[index]) = (_rows[index], _rows[0]);
                for (var i = _rows.Count - 1; i > (current == null ? 0 : 1); i--)
                {
                    var j = Random.Shared.Next(current == null ? 0 : 1, i + 1);
                    (_rows[i], _rows[j]) = (_rows[j], _rows[i]);
                }
            }
            else
            {
                var ordered = _rows.OrderBy(slot => slot.Rank).ToList();
                _rows.Clear();
                _rows.AddRange(ordered);
            }
            _shuffled = shuffle;
            return current is null ? -1 : _rows.FindIndex(slot => ReferenceEquals(slot, current));
        }
    }

    public override void Dispose() { lock (_rows) _disposed = true; }
}
