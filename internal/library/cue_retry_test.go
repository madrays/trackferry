package library

import (
	"context"
	"database/sql"
	"errors"
	"log/slog"
	"path/filepath"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

type retryCueCache struct {
	fakeCueCache
	scope string
	calls []string
	stale bool
}

func (c *retryCueCache) Scope() string              { return c.scope }
func (c *retryCueCache) NeedsCheck(*media.Cue) bool { return c.stale }

func (c *retryCueCache) Verify(ctx context.Context, guid string, src media.CueSource) (*media.Cue, int64, feiniu.CueResult, error) {
	c.calls = append(c.calls, guid)
	return c.fakeCueCache.Verify(ctx, guid, src)
}

func listedCueKey(s feiniu.Song, scope string) string {
	row, _ := remoteRow(s)
	row.Cue.Source.Scope = scope
	return row.CueFingerprint()
}

// Used by tests that need a warm, measured cache before the next scan.
func finishCueScan(t *testing.T, l *Library, want int) *Report {
	t.Helper()
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	if want > 0 {
		measureCuts(t, l, want)
	}
	return l.Status().Last
}
func measureCuts(t *testing.T, l *Library, want int) {
	t.Helper()
	n := 0
	for _, row := range l.index().rows {
		if row.Cue != nil && row.Cue.Version == "" {
			if _, err := l.Media(row.Path).Ready(t.Context()); err != nil {
				t.Fatal(row.Path, err)
			}
			n++
		}
	}
	if n != want {
		t.Fatal(n, want)
	}
}

// Populate a pre-upgrade database without retaining its writer in production.
func legacyCueLibrary(t *testing.T, old map[string]store.CueRejection) *Library {
	t.Helper()
	path := filepath.Join(t.TempDir(), "old.db")
	st, err := store.Open(t.Context(), path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for key, r := range old {
		if _, err = db.Exec("INSERT INTO cue_rejections(fingerprint,reason,retry_after_ms,scope,track_id) VALUES(?,?,?,?,?)", key, r.Reason, r.RetryAfterMS, r.Scope, r.TrackID); err != nil {
			t.Fatal(err)
		}
	}
	return New(t.TempDir(), st, slog.Default())
}

func TestCueUpgradeAndRetry(t *testing.T) {
	ctx := t.Context()
	songs := makeSongs(40)
	c := &retryCueCache{scope: "one"}
	old := map[string]store.CueRejection{"other": {Scope: "two", Reason: "unrelated"}}
	for i := range songs {
		s := &songs[i]
		s.Cue = i%2 == 0
		if !s.Cue {
			s.Audio.Codec = "dts"
		}
		s.Duration = 3960
		old[listedCueKey(*s, c.scope)] = store.CueRejection{Scope: c.scope, Reason: "old", RetryAfterMS: time.Now().Add(time.Hour).UnixMilli(), TrackID: int64(i + 200)}
	}
	l := legacyCueLibrary(t, old)
	f := &fakeRemote{linked: true, songs: songs, total: len(songs)}
	l.Servers, l.CueCache = []Server{Feiniu{f}}, c
	legacy, _ := remoteRow(songs[1])
	legacy.ID = 201
	nas := &recoveryNAS{Library: l}
	refs := keepRow(t, nas, legacy)
	f.err = errors.New("offline")
	if err := l.Scan(ctx); err == nil {
		t.Fatal("partial listing")
	}
	if kept, err := l.st.CueRejections(ctx); err != nil || len(kept) != len(old) {
		t.Fatal(err, kept)
	}
	f.err = nil
	if r := finishCueScan(t, l, 0); r.Skipped != 0 || l.Size() != len(songs) || c.verified != 0 {
		t.Fatal(r)
	}
	for i, s := range songs {
		row, ok := l.Track(int64(i + 200))
		if !ok || row.GUID != s.GUID || row.Cue == nil || row.Size != 0 {
			t.Fatal(i, row)
		}
	}
	if kept, err := l.st.CueRejections(ctx); err != nil || len(kept) != 1 || kept["other"] != old["other"] {
		t.Fatal(err, kept)
	}
	refs.check(t, nas, 0, legacy.Path)
	again := New(l.Dir(), l.st, l.log)
	again.Servers, again.CueCache = l.Servers, c
	if err := again.Load(ctx); err != nil {
		t.Fatal(err)
	}
	m := again.Media("fn:g1")
	if m == nil || m.Prepare == nil {
		t.Fatal(m)
	}
	c.failures = map[string]error{"g1": context.DeadlineExceeded}
	if _, err := m.Ready(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatal(err)
	}
	clear(c.failures)
	if _, err := m.Ready(ctx); err != nil {
		t.Fatal(err)
	}
	if n, ok := again.Track(201); !ok || n.DurationMS != 3000 || n.Size != 120000 {
		t.Fatal(n)
	}
	refs.check(t, &recoveryNAS{Library: again}, 0, legacy.Path)
	c.scope = "two"
	if _, err := m.Ready(ctx); !errors.Is(err, feiniu.ErrCueChanged) {
		t.Fatal(err)
	}
	if err := again.Load(ctx); err != nil || again.Size() != 0 {
		t.Fatal(err, again.Size())
	}
}

func TestCuePlayJoinsPreload(t *testing.T) {
	l, _ := newLib(t, nil)
	s := song(1, "山谷", "甲", "a.flac")
	s.Cue = true
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}}}
	paused, release := make(chan struct{}), make(chan struct{})
	c := &fakeCueCache{onVerify: func(int) { close(paused); <-release }}
	l.CueCache = c
	finishCueScan(t, l, 0)
	m := l.Media("fn:g1")
	done := make(chan error, 2)
	go func() { _, err := m.Ready(media.Preload(t.Context())); done <- err }()
	<-paused
	go func() { _, err := m.Ready(t.Context()); done <- err }()
	close(release)
	for range 2 {
		if err := <-done; err != nil {
			t.Fatal(err)
		}
	}
	if c.verified != 1 {
		t.Fatal(c.verified)
	}
}
