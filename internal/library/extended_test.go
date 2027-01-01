package library

import (
	"context"
	"fmt"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/stream"
)

func TestFeiniuLargeFirstListing(t *testing.T) {
	l, _ := newLib(t, nil)
	const cuts, apes, dts = 17298, 15792, 351
	songs := makeSongs(cuts + apes + dts)
	for i := range songs {
		s := &songs[i]
		s.Duration = 200000
		switch {
		case i < cuts:
			s.Cue = true
			s.TrackNo = i%10 + 1
			s.Audio.Path = fmt.Sprintf("专辑/%d.ape", i/10)
			s.Audio.Size = 123456789
		case i < cuts+apes:
			s.Audio.Path = fmt.Sprintf("单曲/%d.APE", i)
		default:
			s.Audio.Path = fmt.Sprintf("单曲/%d.dts", i)
		}
	}
	c := &fakeCueCache{}
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
	l.CueCache = c
	start := time.Now()
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	listed := time.Now()
	if l.Size() != len(songs) || c.verified != 0 || l.Status().Last.Skipped != 0 {
		t.Fatal(l.Status().Last, c.verified)
	}
	t.Logf("首次同步 %d 首 %v，返回时全部可见，整曲转码 %d", l.Size(), listed.Sub(start), c.verified)
	for _, i := range []int{0, 5, 9, cuts, cuts + apes, len(songs) - 1} {
		row, ok := l.ByPath("fn:" + songs[i].GUID)
		if !ok || row.GUID != songs[i].GUID || (row.Cue == nil) != (i >= cuts && i < cuts+apes) || row.Cue == nil && row.Format != "ape" {
			t.Fatal(row)
		}
	}
}

func TestBackgroundCueBecomesPushable(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	l, _ := newLib(t, nil)
	s := song(1, "山谷", "甲", "a.dts")
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}}}
	l.CueCache = &fakeCueCache{}
	srv := stream.New("", t.TempDir())
	srv.Media = l.Media
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	first, _ := l.ByPath("fn:g1")
	if srv.PushError(first) != stream.ErrPending {
		t.Fatal(first)
	}
	done := make(chan struct{})
	go func() { defer close(done); l.runCues(ctx) }()
	defer func() { cancel(); <-done }()
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		row, ok := l.Track(first.ID)
		if ok && srv.PushError(row) == nil && row.Cue != nil && row.Cue.Source.DTS && row.DurationMS == 3000 {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("background conversion not published")
}

func TestExtendedFeiniuMetadata(t *testing.T) {
	for _, name := range []string{"ape", "wv", "aiff", "aif", "opus", "dsf", "dff", "mpc", "tta", "tak", "oga"} {
		for _, field := range []string{"file", "format", "container", "codec"} {
			s := song(1, "试音", "甲", "untagged")
			switch field {
			case "file":
				s.Audio.Path += "." + name
			case "format":
				s.Audio.Format = name
			case "container":
				s.Audio.Container = name
			case "codec":
				s.Audio.Codec = name
			}
			row, why := remoteRow(s)
			if why != "" || row.Format != name || row.Cue != nil || !stream.NeedsCopy(row) {
				t.Fatal(field, name, row, why)
			}
			s.Cue = true
			row, why = remoteRow(s)
			if why != "" || row.Cue == nil || row.Cue.Source.Format != name || row.Format != "mp3" {
				t.Fatal(field, name, row, why)
			}
		}
	}
}
