package library

import (
	"context"
	"fmt"
	"os"
	"sync/atomic"
	"testing"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/feiniu"
)

type gatedInspector struct {
	FileInspector
	start, release chan struct{}
}

func (g gatedInspector) Inspect(ctx context.Context, file string) (audio.Meta, string, error) {
	close(g.start)
	select {
	case <-ctx.Done():
		return audio.Meta{}, "", ctx.Err()
	case <-g.release:
		return audio.Meta{Title: "本地"}, "", nil
	}
}
func TestCuePlayDuringSlowFolder(t *testing.T) {
	l, dir := newLib(t, nil)
	s := song(1, "渡口", "甲", "a.dts")
	s.Duration = 3000
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}}}
	c := &fakeCueCache{}
	l.CueCache = c
	if err := l.st.SetSetting(t.Context(), SettingOrder, "feiniu,files"); err != nil {
		t.Fatal(err)
	}
	finishCueScan(t, l, 0)
	put(t, dir, "test.ape", []byte("test"))
	gate := gatedInspector{start: make(chan struct{}), release: make(chan struct{})}
	l.Inspector = gate
	done := make(chan error, 1)
	go func() { done <- l.Scan(t.Context()) }()
	select {
	case <-gate.start:
	case err := <-done:
		t.Fatal("probe not reached", err)
	case <-time.After(4 * time.Second):
		t.Fatal("no probe")
	}
	ready := make(chan error, 1)
	go func() { _, err := l.Media("fn:g1").Ready(t.Context()); ready <- err }()
	select {
	case err := <-ready:
		if err != nil {
			t.Error(err)
		}
	case <-time.After(750 * time.Millisecond):
		t.Error("first play blocked on unrelated folder scan")
	}
	close(gate.release)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if row, _ := l.ByPath("fn:g1"); row.Cue == nil || row.Cue.Version == "" {
		t.Error("lost measured song")
	}
}

func TestCuePublicationDoesNotReload(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	n := 128
	if os.Getenv("TF_MEASURE_CUES") != "" {
		n = 17298
	}
	songs := makeSongs(n)
	for i := range songs {
		songs[i].Cue = true
		songs[i].Duration = 3960
	}
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: n}}}
	l.CueCache = &fakeCueCache{}
	finishCueScan(t, l, 0)
	before := l.Snapshot()
	l.randomBlocked(l.index())
	loads := 0
	l.SetLoadHook(func(context.Context) { loads++ })
	start := time.Now()
	for i := range 6 {
		if _, err := l.Media(fmt.Sprintf("fn:g%d", i)).Ready(ctx); err != nil {
			t.Fatal(err)
		}
	}
	t.Logf("%d songs, six foreground measurements: %v, reloads=%d", n, time.Since(start), loads)
	if l.randomCache.index != nil && l.randomCache.index != l.index() {
		t.Error("random exclusions retain songs from before publication")
	}
	if loads != 0 {
		t.Errorf("rebuilt whole library %d times", loads)
	}
	for i := range 6 {
		row, _ := l.ByPath(fmt.Sprintf("fn:g%d", i))
		was, _ := before.Track(row.ID)
		if was.Cue.Version != "" || row.Cue.Version == "" || row.Size == 0 {
			t.Fatal(was, row)
		}
	}
	if v, err := l.st.LibraryVersion(ctx); err != nil || v != l.Snapshot().Version() {
		t.Fatal(v, err, l.Snapshot().Version())
	}
}

func TestCueBackgroundPublication(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	n := 6
	if os.Getenv("TF_MEASURE_CUES") != "" {
		n = 17298
	}
	l, _ := newLib(t, nil)
	songs := makeSongs(n)
	for i := range songs[:6] {
		songs[i].Cue = true
		songs[i].Duration = 3960
	}
	var mid atomic.Int64
	l.CueCache = &fakeCueCache{onVerify: func(n int) {
		if n == 5 {
			v, _ := l.st.LibraryVersion(ctx)
			mid.Store(v)
		}
	}}
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: n}}}
	finishCueScan(t, l, 0)
	var loads atomic.Int32
	l.SetLoadHook(func(context.Context) { loads.Add(1) })
	v := l.Snapshot().Version()
	start := time.Now()
	done := make(chan struct{})
	go func() { defer close(done); l.runCues(ctx) }()
	defer func() { cancel(); <-done }()
	for l.Snapshot().Version() < v+6 {
		if time.Since(start) > 20*time.Second {
			t.Fatal("batch not published")
		}
		time.Sleep(time.Millisecond * 10)
	}
	t.Logf("%d songs, six background measurements: %v, reloads=%d, saved before fifth=%d", n, time.Since(start), loads.Load(), mid.Load()-v)
	if loads.Load() != 0 || mid.Load() > v+1 {
		t.Error("rebuilt library or committed intermediate results separately")
	}
}

type heldListing struct {
	*fakeRemote
	started, resume chan struct{}
}

func (f heldListing) Songs(ctx context.Context, page, size int) ([]feiniu.Song, int, error) {
	if page == 1 {
		close(f.started)
		<-f.resume
	}
	return f.fakeRemote.Songs(ctx, page, size)
}

func TestCueFirstPlayOverlapsFavoriteScan(t *testing.T) {
	l, _ := newLib(t, nil)
	sg := song(1, "雨", "甲", "a.dts")
	sg.Duration = 3960
	f := &fakeRemote{linked: true, songs: []feiniu.Song{sg}, total: 1}
	l.Servers = []Server{Feiniu{f}}
	l.CueCache = &fakeCueCache{}
	finishCueScan(t, l, 0)
	f.songs[0].Favorite = true
	hold := heldListing{f, make(chan struct{}), make(chan struct{})}
	l.Servers = []Server{Feiniu{hold}}
	scanDone := make(chan error, 1)
	go func() { scanDone <- l.Scan(t.Context()) }()
	<-hold.started
	m, err := l.Media("fn:g1").Ready(t.Context())
	close(hold.resume)
	if scanErr := <-scanDone; scanErr != nil || err != nil {
		t.Fatal(scanErr, err)
	}
	got, _ := l.ByPath("fn:g1")
	if !got.Favorite || got.Cue.Version != m.Version || got.Size != m.Size {
		t.Fatal("overwrote measurement", got.Favorite, got.Cue)
	}
}
