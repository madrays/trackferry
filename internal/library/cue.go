package library

import (
	"context"
	"os"
	"slices"
	"strings"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

type CueCache interface {
	Scope() string
	NeedsCheck(*media.Cue) bool
	Verify(context.Context, string, media.CueSource) (*media.Cue, int64, feiniu.CueResult, error)
	Open(context.Context, string, *media.Cue, int64) (media.Reader, error)
}

func (r *Report) skip(why, name string) {
	r.Skipped++
	if r.SkippedBy == nil {
		r.SkippedBy, r.SkippedSome = map[string]int{}, map[string][]string{}
	}
	r.SkippedBy[why]++
	if len(r.SkippedSome[why]) < 3 {
		r.SkippedSome[why] = append(r.SkippedSome[why], name)
	}
}

// A first play, a prefetch and a download may arrive together. Only the
// resolved representation is allowed to reach a token or a byte range.
type cueLoad struct {
	done chan struct{}
	m    *media.Representation
	err  error
}

func (l *Library) prepareCue(ctx context.Context, t store.TrackRow) (*media.Representation, error) {
	key := t.Cue.CacheID
	v, joined := l.cueLoads.LoadOrStore(key, &cueLoad{done: make(chan struct{})})
	job := v.(*cueLoad)
	if joined {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-job.done:
			if job.err == nil && ctx.Value(batchKey{}) == nil {
				// A foreground listener need not wait for the batch to fill.
				if row, ok := l.cueAt(t.Path); ok && row.Cue.CacheID == key {
					if err := l.Load(ctx); err != nil {
						return nil, err
					}
				}
			}
			return job.m, job.err
		}
	}
	defer func() {
		if job.err != nil || ctx.Value(batchKey{}) == nil {
			l.cueLoads.Delete(key)
		}
	}()
	defer close(job.done)
	job.m, job.err = l.measureCue(ctx, t)
	return job.m, job.err
}

func (l *Library) measureCue(ctx context.Context, t store.TrackRow) (*media.Representation, error) {
	current := func() (store.TrackRow, bool) {
		cur, ok := l.cueAt(t.Path)
		return cur, ok && cur.ID == t.ID && cur.Cue.Source == t.Cue.Source && cur.FilePath == t.FilePath && cur.AddedMS == t.AddedMS && l.CueCache.Scope() == t.Cue.Source.Scope
	}
	cur, ok := current()
	if !ok {
		return nil, feiniu.ErrCueChanged
	}
	if cur.Cue.CacheID != t.Cue.CacheID {
		if cur.Cue.Version != "" {
			return l.readyCue(cur), nil
		}
		return nil, feiniu.ErrCueChanged
	}
	cue, size, got, err := l.CueCache.Verify(ctx, t.GUID, t.Cue.Source)
	if err != nil {
		return nil, err
	}
	if size <= 0 || got.Duration <= 0 || cue == nil || cue.Version == "" || cue.Source != t.Cue.Source {
		return nil, feiniu.ErrCueChanged
	}

	// Never hold a scan or index lock while the NAS works. A later scan may
	// have replaced the file, recovered a single or switched accounts.
	l.scanMu.Lock()
	defer l.scanMu.Unlock()
	cur, ok = current()
	if !ok || cur.Cue.CacheID != t.Cue.CacheID {
		return nil, feiniu.ErrCueChanged
	}
	cur.Cue, cur.Size, cur.DurationMS, cur.SampleRate = cue, size, got.Duration.Round(time.Millisecond).Milliseconds(), got.SampleRate
	if err := l.st.MeasureCue(ctx, cur, t.Cue.CacheID); err != nil {
		return nil, err
	}
	if ctx.Value(batchKey{}) == nil {
		if err := l.Load(context.WithoutCancel(ctx)); err != nil {
			return nil, err
		}
	}
	return l.readyCue(cur), nil
}

func (l *Library) readyCue(t store.TrackRow) *media.Representation {
	m := &media.Representation{Format: t.Format, Size: t.Size, Duration: time.Duration(t.DurationMS) * time.Millisecond, Version: t.Cue.Version}
	m.Open = func(ctx context.Context) (media.Reader, error) {
		cur, ok := l.cueAt(t.Path)
		if !ok || cur.ID != t.ID || cur.Cue.CacheID != t.Cue.CacheID || l.CueCache.Scope() != t.Cue.Source.Scope {
			return nil, feiniu.ErrCueChanged
		}
		return l.CueCache.Open(ctx, t.GUID, t.Cue, t.Size)
	}
	return m
}

// Look up the actual copy, including a secondary Feiniu copy. ByPath
// deliberately returns the displayed twin, which may be a different file.
func (l *Library) cueAt(rel string) (store.TrackRow, bool) {
	if !strings.HasPrefix(rel, RemotePrefix) && !virtual(rel) {
		return store.TrackRow{}, false
	}
	x := l.index()
	i, ok := x.byPath[rel]
	if !ok {
		return store.TrackRow{}, false
	}
	t := x.rows[i]
	if t.Path == rel {
		if orig, ok := x.stored[i]; ok {
			t.Title, t.Artist = orig.Title, orig.Artist
		}
		return t, t.Cue != nil
	}
	for _, other := range x.twins[t.ID] {
		if other.Path == rel {
			return other, other.Cue != nil
		}
	}
	return store.TrackRow{}, false
}

func (l *Library) IsCue(guid string) bool {
	x := l.index()
	if x.feiniu.hidden[guid] {
		return true
	}
	if _, cut := x.feiniu.refs[RemotePrefix+guid]; cut {
		return x.feiniu.singles[guid] == ""
	}
	_, ok := l.cueAt(RemotePrefix + guid)
	return ok
}

func (l *Library) Media(rel string) *media.Representation {
	t, ok := l.cueAt(rel)
	if !ok {
		if virtual(rel) {
			return &media.Representation{Open: func(context.Context) (media.Reader, error) { return nil, os.ErrNotExist }}
		}
		return nil
	}
	m := &media.Representation{Format: t.Format, Size: t.Size, Duration: time.Duration(t.DurationMS) * time.Millisecond, Version: t.Cue.Version}
	if t.Cue.Local != nil {
		m.Local = true
		m.Open = func(ctx context.Context) (media.Reader, error) { return l.openLocalCue(ctx, t) }
		if t.Cue.Local.FLAC != nil {
			m.FLACLayout = func(ctx context.Context) (*media.FLACLayout, error) { return l.localFLACLayout(ctx, t) }
		}
		return m
	}
	m.Open = func(context.Context) (media.Reader, error) { return nil, feiniu.ErrCueChanged }
	m.Size = 0
	if srv := l.ServerOf(rel); srv == nil || !srv.Ready() || l.CueCache == nil || l.CueCache.Scope() != t.Cue.Source.Scope {
		return m
	}
	if t.Cue.Version != "" && !l.CueCache.NeedsCheck(t.Cue) {
		return l.readyCue(t)
	}
	m.Prepare = func(ctx context.Context) (*media.Representation, error) { return l.prepareCue(ctx, t) }
	return m
}

type batchKey struct{}

// Only one worker. Publish the first success promptly and amortize subsequent
// index rebuilds. A failed start is retried on a future scan or on demand.
func (l *Library) runCues(ctx context.Context) {
	ctx = context.WithValue(media.Preload(ctx), batchKey{}, true)
	var cursor int
	for {
		select {
		case <-ctx.Done():
			return
		case <-l.cueWake:
		}
		gen := l.cueGeneration.Load()
		x := l.index()
		if x.feiniu.scope == "" {
			continue
		}
		var paths []string
		for p := range x.byPath {
			if !strings.HasPrefix(p, RemotePrefix) {
				continue
			}
			if row, ok := l.cueAt(p); ok && row.Cue.Local == nil && row.Cue.Version == "" {
				paths = append(paths, p)
			}
		}
		if len(paths) == 0 {
			continue
		}
		slices.Sort(paths)
		cursor %= len(paths)
		var pending []string
		var last time.Time
		publish := func() {
			if len(pending) == 0 {
				return
			}
			if err := l.Load(ctx); err != nil && ctx.Err() == nil {
				l.log.Warn("曲库　单曲信息稍后更新", "原因", err)
			}
			for _, k := range pending {
				l.cueLoads.Delete(k)
			}
			pending = pending[:0]
			last = time.Now()
		}
		for range paths {
			select {
			case <-ctx.Done():
				publish()
				return
			case <-time.After(300 * time.Millisecond):
			}
			if gen != l.cueGeneration.Load() {
				break
			}
			p := paths[cursor]
			cursor = (cursor + 1) % len(paths)
			t, ok := l.cueAt(p)
			if !ok || t.Cue.Version != "" || t.Cue.Source.Scope != l.CueCache.Scope() {
				continue
			}
			if _, err := l.prepareCue(ctx, t); err == nil {
				pending = append(pending, t.Cue.CacheID)
			}
			if len(pending) >= 128 || time.Since(last) > time.Minute {
				publish()
			}
		}
		publish()
	}
}
