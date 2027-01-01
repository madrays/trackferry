package main

import (
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/library"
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
