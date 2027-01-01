package main

import (
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/intent"
	"trackferry/internal/library"
	"trackferry/internal/lists"
	"trackferry/internal/media"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

func TestAPEOutputMatrix(t *testing.T) {
	for _, remote := range []bool{true, false} {
		for _, ff := range []bool{true, false} {
			ctx := t.Context()
			root := t.TempDir()
			st, err := store.Open(ctx, filepath.Join(root, "index.db"))
			if err != nil {
				t.Fatal(err)
			}
			defer st.Close()
			fn := &wmaLibrary{twinServer: twinServer{kind: "feiniu", prefix: "fn:"}}
			lib := library.New(root, st, slog.Default())
			s := stream.New("http://music.example.com", root)
			encoder := ""
			if ff {
				encoder = filepath.Join(root, "encoder")
				if err := os.WriteFile(encoder, []byte("#!/bin/sh\nfor out in \"$@\"; do :; done\ncat \"$(dirname \"$0\")/frames\" > \"$out\"\n"), 0700); err != nil {
					t.Fatal(err)
				}
				frame := make([]byte, 960*50)
				for i := 0; i < len(frame); i += 960 {
					copy(frame[i:], []byte{0xff, 0xfb, 0xe4, 0x64})
				}
				if err := os.WriteFile(filepath.Join(root, "frames"), frame, 0600); err != nil {
					t.Fatal(err)
				}
			}
			s.MP3 = stream.NewMP3(encoder, t.TempDir(), 1<<20)
			row := store.TrackRow{Path: "rain.ape", Format: "ape", Title: "雨", DurationMS: 1200, SampleRate: 48000, Size: 8}
			if remote {
				lib.Servers = []library.Server{fn}
				row.Path, row.GUID, row.FilePath = "fn:rain", "rain", "rain.ape"
			} else if err := os.WriteFile(filepath.Join(root, row.Path), []byte("original"), 0600); err != nil {
				t.Fatal(err)
			}
			libraryStreams(lib, s, &feiniu.Manager{}, slog.Default())
			lib.CueCache = &wmaScope{account: "one"}
			if err := st.SaveTracks(ctx, 1, []store.TrackRow{row}, nil); err != nil {
				t.Fatal(err)
			}
			if err := lib.Load(ctx); err != nil {
				t.Fatal(err)
			}
			got, ok := lib.ByPath(row.Path)
			if !ok {
				t.Fatal(row)
			}
			rt, ok := (&routing.Router{Library: lib}).Next(got.ID, "")
			if !ok {
				t.Fatal(got)
			}
			d := takeover.Dispatcher{Streams: s, Log: slog.Default()}
			alarm := store.Alarm{SourceKind: "track", SourceRef: fmt.Sprintf(`{"track_id":%d}`, got.ID)}
			_, alarmErr := resolveAlarmRoute(ctx, alarm, 1, (&routing.Router{Library: lib}).ForOutput(s.PushError), lib, nil)
			if (alarmErr == nil) != (ff || remote) {
				t.Fatal(alarmErr)
			}
			a, played, ae := d.TrackOf("sp", rt, nil)
			m, ce := castTrack(ctx, got, st, s, slog.Default())
			if !remote && !ff {
				if !errors.Is(ae, stream.ErrUnsupported) || !errors.Is(ce, stream.ErrUnsupported) || played || m.URL != "" {
					t.Fatal(ae, ce)
				}
				continue
			}
			if ae != nil || ce != nil || !played || !a.MP3 || !strings.HasSuffix(a.URL, ".mp3") || m.Type != "audio/mpeg" || !strings.HasSuffix(m.URL, ".mp3") || remote && fn.conversions != 1 {
				t.Fatal(remote, ff, ae, ce, m, fn.conversions)
			}
			if remote && !ff {
				s.MP3.SetDir(t.TempDir())
				fn.fail = true
				if _, err := castTrack(ctx, got, st, s, slog.Default()); !errors.Is(err, stream.ErrConversion) || fn.opens != 0 {
					t.Fatal(err, fn.opens)
				}
			}
			got.Cue = &media.Cue{CacheID: "pending"}
			got.Format = "mp3"
			if _, err := castTrack(ctx, got, st, s, slog.Default()); !errors.Is(err, stream.ErrPending) {
				t.Fatal(err)
			}
		}
	}
}

func TestAlarmAndVoicePlayablePool(t *testing.T) {
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "songs.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	lib := library.New(t.TempDir(), st, slog.Default())
	rows := []store.TrackRow{{Path: "a.mp3", Title: "甲", Format: "mp3"}, {Path: "b.ape", Title: "乙", Format: "ape"}, {Path: "c.mp3", Title: "丙", Format: "mp3"}, {Path: "d.mp3", Title: "丁", Format: "mp3"}}
	for i := range rows {
		rows[i].Artist = "测试"
		rows[i].DurationMS = 10000
	}
	rows[1].DurationMS = 100000
	if err = st.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	if err = lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	svc := &lists.Service{St: st, Lib: lib, Log: slog.Default()}
	if err = svc.Start(ctx); err != nil {
		t.Fatal(err)
	}
	list, err := svc.CreateLocal(ctx, "闹钟")
	if err != nil {
		t.Fatal(err)
	}
	if n, err := svc.Add(ctx, list.ID, []lists.Song{{Track: 1}, {Track: 2}, {Track: 3}, {Track: 4}}); err != nil || n != 4 {
		t.Fatal(n, err)
	}
	alarm := store.Alarm{SourceKind: "list", SourceRef: fmt.Sprintf(`{"list_id":%q}`, list.ID)}
	r := (&routing.Router{Library: lib}).ForOutput(stream.New("", t.TempDir()).PushError)
	for i, id := range []int64{1, 3, 4, 1} {
		rt, err := resolveAlarmRoute(ctx, alarm, i+1, r, lib, svc)
		if err != nil || rt.TrackID != id {
			t.Errorf("round %d want %d got %v %v", i+1, id, rt, err)
		}
	}
	for _, kind := range []string{intent.KindRandom, intent.KindArtist} {
		rt := r.Decide(ctx, intent.Intent{Kind: kind, Artist: "测试"}, "来首歌")
		if len(rt.Queue()) != 3 || len(rt.Order()) != 3 || rt.Queue()[0] != rt.TrackID || slices.Contains(rt.Queue(), int64(2)) || slices.Contains(rt.Order(), int64(2)) {
			t.Errorf("different first/follow pools: %s, first=%d queue=%v order=%v", kind, rt.TrackID, rt.Queue(), rt.Order())
		}
		if rt.TrackID == 0 || rt.TrackID == 2 {
			t.Errorf("%s did not choose playable track: %d", kind, rt.TrackID)
		}
	}
	checks := 0
	r = (&routing.Router{Library: lib}).ForOutput(func(store.TrackRow) error { checks++; return nil })
	if rt := r.Decide(ctx, intent.Intent{Kind: intent.KindSong, Title: "甲", Artist: "测试"}, "甲"); rt.TrackID != 1 || checks != 1 {
		t.Errorf("selected %d, checked %d times", rt.TrackID, checks)
	}
}
