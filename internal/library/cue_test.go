package library

import (
	"context"
	"errors"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
)

type fakeCueCache struct {
	CueCache
	verified int
	failures map[string]error
	onVerify func(int)
}

func (f *fakeCueCache) Scope() string              { return "test" }
func (f *fakeCueCache) NeedsCheck(*media.Cue) bool { return false }
func (f *fakeCueCache) Verify(ctx context.Context, guid string, src media.CueSource) (*media.Cue, int64, feiniu.CueResult, error) {
	f.verified++
	if f.onVerify != nil {
		f.onVerify(f.verified)
	}
	return &media.Cue{Source: src, CacheID: guid, Version: guid + "-audio", MissingMS: 960}, 120000, feiniu.CueResult{SampleRate: 48000, Duration: 3 * time.Second}, f.failures[guid]
}

func TestCueSyncAndReopen(t *testing.T) {
	ctx := t.Context()
	l, dir := newLib(t, nil)
	songs := []feiniu.Song{song(1, "月光", "甲", "a.flac"), song(2, "山谷", "甲", "a.flac"), song(3, "星空", "甲", "a.flac"), song(4, "海洋", "甲", "a.flac"), song(5, "晨雾", "甲", "b.mp3")}
	for i := range songs[:4] {
		s := &songs[i]
		s.Cue = true
		s.Duration = 3960
		s.Audio.Size = 999999
		s.Audio.SampleRate = 48000
		s.TrackNo = i + 1
	}
	f := &fakeRemote{linked: true, songs: songs, total: len(songs)}
	cache := &fakeCueCache{failures: map[string]error{"g3": feiniu.ErrCueStart, "g4": feiniu.ErrCueLength}}
	l.CueCache = cache
	l.Servers = []Server{Feiniu{f}}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	before := l.Status()
	if before.Tracks != 5 || before.Last.CuePending != 0 || before.Last.Skipped != 0 || cache.verified != 0 {
		t.Fatal(before)
	}
	for i, song := range songs[:4] {
		path := "fn:" + song.GUID
		row, ok := l.ByPath(path)
		if !ok || row.Cue == nil || row.Size != 0 || row.Cue.Version != "" || !l.IsCue(song.GUID) {
			t.Fatal(row)
		}
		m, err := l.Media(path).Ready(ctx)
		if !errors.Is(err, cache.failures[song.GUID]) || (i < 2 && (m.Size != 120000 || m.Duration != 3*time.Second)) {
			t.Fatal(m, err)
		}
	}
	if l.Size() != 5 {
		t.Fatal("failed conversion removed a song")
	}
	a, _ := l.ByPath("fn:g1")
	b, ok := l.ByPath("fn:g2")
	if !ok || b.ID == a.ID || b.Size != 120000 || b.DurationMS != 3000 || b.Format != "mp3" || b.TrackNo != 2 || b.Cue.MissingMS != 960 || b.Cue.Source.Size != 999999 {
		t.Fatal(a, b)
	}
	if res := l.Song("山谷", "甲", "山谷"); len(res.Matches) == 0 || res.Matches[0].ID != b.ID {
		t.Fatal(res)
	}
	if _, _, matched := l.AwaitImportedTrack(ctx, "山谷", "甲", "new.mp3", []string{KindFeiniu}, time.Nanosecond); matched {
		t.Fatal("matched an existing CUE as a new import")
	}
	reopened := New(dir, l.st, l.log)
	reopened.Servers = l.Servers
	reopened.CueCache = cache
	if err := reopened.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if m := reopened.Media(b.Path); m == nil || m.Size != b.Size || m.Version != b.Cue.Version {
		t.Fatal(m)
	}
	if err := reopened.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if r := reopened.Status().Last; r.Added != 0 || r.Skipped != 0 || cache.verified != 4 {
		t.Fatal(r, cache.verified)
	}
	// The next attempt needs no rescan, even for an invalid starting point.
	delete(cache.failures, "g3")
	if _, err := reopened.Media("fn:g3").Ready(ctx); err != nil || cache.verified != 5 {
		t.Fatal(err)
	}
	f.songs[1].Duration = 5000
	cache.failures["g2"] = errors.New("offline")
	if err := reopened.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := reopened.Media(b.Path).Ready(ctx); err == nil {
		t.Fatal("played old generation")
	}
	if got, ok := reopened.ByPath(b.Path); !ok || got.ID != b.ID || got.DurationMS != 5000 || got.Cue.Version != "" {
		t.Fatal(got)
	}
}

func TestCueSupersededScanCannotPublish(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	s := song(1, "山谷", "甲", "a.flac")
	s.Cue, s.Duration = true, 5000
	f := &fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}
	l.Servers = []Server{Feiniu{f}}
	l.CueCache = &fakeCueCache{onVerify: func(int) {
		f.songs = []feiniu.Song{song(2, "替代", "甲", "b.mp3")}
		f.total = 1
		if err := l.Scan(ctx); err != nil {
			t.Fatal(err)
		}
	}}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := l.Media("fn:g1").Ready(ctx); !errors.Is(err, feiniu.ErrCueChanged) || l.Size() != 1 || l.IsCue("g1") {
		t.Fatal(err, l.Size())
	}
}
