package library

import (
	"context"
	"maps"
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

func (l *Library) sameCue(t, old store.TrackRow) bool {
	return old.Cue != nil && old.Cue.Source == t.Cue.Source && old.FilePath == t.FilePath && old.AddedMS == t.AddedMS &&
		(old.Cue.DTSFile == "" || t.Cue.DTSFile == "" || old.Cue.DTSFile == t.Cue.DTSFile) && !l.CueCache.NeedsCheck(old.Cue)
}

func copyMeasurement(dst *store.TrackRow, t store.TrackRow) {
	dst.Cue, dst.Size, dst.DurationMS, dst.SampleRate = t.Cue, t.Size, t.DurationMS, t.SampleRate
}

// A first play, a prefetch and a download may arrive together. Only the
// resolved representation is allowed to reach a token or a byte range.
type cueLoad struct {
	done chan struct{}
	row  store.TrackRow
	err  error
}

// Successful measurements stay shared until publication. A foreground
// listener can publish just its song without waiting for the background batch.
func (l *Library) measureCue(ctx context.Context, t store.TrackRow) (store.TrackRow, error) {
	key := t.Cue.CacheID
	v, joined := l.cueLoads.LoadOrStore(key, &cueLoad{done: make(chan struct{})})
	job := v.(*cueLoad)
	if joined {
		select {
		case <-ctx.Done():
			return t, ctx.Err()
		case <-job.done:
			return job.row, job.err
		}
	}
	defer close(job.done)
	cur, ok := l.cueAt(t.Path)
	switch {
	case !ok || cur.ID != t.ID || cur.Cue.Source != t.Cue.Source || cur.FilePath != t.FilePath || cur.AddedMS != t.AddedMS || l.CueCache.Scope() != t.Cue.Source.Scope:
		job.err = feiniu.ErrCueChanged
	case cur.Cue.CacheID != key:
		job.row = cur
		if cur.Cue.Version == "" {
			job.err = feiniu.ErrCueChanged
		}
	default:
		cue, size, got, err := l.CueCache.Verify(ctx, t.GUID, t.Cue.Source)
		if err == nil && (size <= 0 || got.Duration <= 0 || cue == nil || cue.Version == "" || cue.Source != t.Cue.Source) {
			err = feiniu.ErrCueChanged
		}
		if err == nil {
			cue.DTSFile = t.Cue.DTSFile
		}
		t.Cue, t.Size, t.DurationMS, t.SampleRate = cue, size, got.Duration.Round(time.Millisecond).Milliseconds(), got.SampleRate
		job.row, job.err = t, err
	}
	if job.err != nil {
		l.cueLoads.Delete(key)
	}
	return job.row, job.err
}

func (l *Library) prepareCue(ctx context.Context, t store.TrackRow) (*media.Representation, error) {
	row, err := l.measureCue(ctx, t)
	if err != nil {
		return nil, err
	}
	if err = l.publishCues(ctx, map[string]store.TrackRow{t.Cue.CacheID: row}); err != nil {
		return nil, err
	}
	cur, ok := l.cueAt(row.Path)
	if !ok || cur.ID != row.ID || cur.Cue.CacheID != row.Cue.CacheID || cur.Cue.Source.Scope != l.CueCache.Scope() {
		return nil, feiniu.ErrCueChanged
	}
	return l.readyCue(cur), nil
}

// Like favourite changes, measurements preserve the immutable search and
// folder indexes. Only the affected row arrays need a private copy.
func (l *Library) publishCues(ctx context.Context, batch map[string]store.TrackRow) error {
	l.loadMu.Lock()
	defer l.loadMu.Unlock()
	for key, t := range batch {
		defer l.cueLoads.Delete(key)
		cur, ok := l.cueAt(t.Path)
		if !ok || cur.ID != t.ID || cur.Cue.Source.Scope != l.CueCache.Scope() || cur.Cue.CacheID != key || cur.Cue.DTSFile != t.Cue.DTSFile {
			delete(batch, key)
		}
	}
	if len(batch) == 0 {
		return nil
	}
	v, err := l.st.MeasureCues(ctx, batch)
	if err != nil {
		return err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	x := l.copyForMarks()
	x.twins = maps.Clone(x.twins)
	for _, t := range batch {
		i := x.byID[t.ID]
		dst := &x.rows[i]
		if dst.ID != t.ID {
			others := slices.Clone(x.twins[dst.ID])
			x.twins[dst.ID] = others
			dst = &others[slices.IndexFunc(others, func(r store.TrackRow) bool { return r.ID == t.ID })]
		}
		copyMeasurement(dst, t)
	}
	l.idx = x
	l.publishVersions(v, len(batch))
	return nil
}

// DTSAvailable never fetches a file for an audio badge.
func (l *Library) DTSAvailable(t store.TrackRow) bool {
	cache, ok := l.CueCache.(interface{ DTSAvailable(string, *media.Cue) bool })
	return ok && cache.DTSAvailable(t.GUID, t.Cue)
}

func (l *Library) readyCue(t store.TrackRow) *media.Representation {
	m := &media.Representation{Format: t.Format, Size: t.Size, Duration: time.Duration(t.DurationMS) * time.Millisecond, Version: t.Cue.Version}
	current := func() bool {
		cur, ok := l.cueAt(t.Path)
		return ok && cur.ID == t.ID && cur.Cue.CacheID == t.Cue.CacheID && l.CueCache.Scope() == t.Cue.Source.Scope
	}
	m.Open = func(ctx context.Context) (media.Reader, error) {
		if !current() {
			return nil, feiniu.ErrCueChanged
		}
		return l.CueCache.Open(ctx, t.GUID, t.Cue, t.Size)
	}
	cache, supported := l.CueCache.(interface {
		OpenDTS(context.Context, string, *media.Cue, time.Duration) (media.Reader, string, error)
	})
	if format := t.Cue.OriginalFormat(); format != "" && supported {
		m.DTS = &media.DTSOriginal{Format: format, Size: t.Cue.Source.Size, File: t.Cue.OriginalID()}
		m.DTS.Open = func(ctx context.Context) (media.Reader, string, error) {
			valid := func() bool {
				cur, ok := l.cueAt(t.Path)
				return ok && cur.ID == t.ID && *cur.Cue == *t.Cue && l.CueCache.Scope() == t.Cue.Source.Scope
			}
			if !valid() {
				return nil, "", feiniu.ErrCueChanged
			}
			r, tag, err := cache.OpenDTS(ctx, t.GUID, t.Cue, m.Duration)
			if err != nil {
				return nil, "", err
			}
			if !valid() {
				r.Close()
				return nil, "", feiniu.ErrCueChanged
			}
			return r, tag, nil
		}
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

// Publish the first success promptly, then batch the writes. Failed starts
// stay listed and can be retried on a future scan or on demand.
func (l *Library) runCues(ctx context.Context) {
	ctx = media.Preload(ctx)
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
		pending := make(map[string]store.TrackRow)
		var last time.Time
		publish := func() {
			if len(pending) == 0 {
				return
			}
			if err := l.publishCues(ctx, pending); err != nil && ctx.Err() == nil {
				l.log.Warn("曲库　单曲信息稍后更新", "原因", err)
			}
			clear(pending)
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
			if row, err := l.measureCue(ctx, t); err == nil {
				pending[t.Cue.CacheID] = row
			}
			if len(pending) >= 128 || time.Since(last) > time.Minute {
				publish()
			}
		}
		publish()
	}
}
