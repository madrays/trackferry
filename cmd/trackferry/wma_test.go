package main

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"trackferry/internal/api"
	"trackferry/internal/feiniu"
	"trackferry/internal/library"
	"trackferry/internal/media"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

type wmaScope struct {
	castCache
	account string
}

func (s *wmaScope) Scope() string { return s.account }

type wmaLibrary struct {
	twinServer
	short time.Duration
	fail  bool
}

func (s *wmaLibrary) Open(_ context.Context, guid, rng string) (*http.Response, error) {
	s.opened = guid
	s.opens++
	if s.fail {
		return nil, io.ErrUnexpectedEOF
	}
	w := httptest.NewRecorder()
	w.Header().Set("Content-Type", "application/octet-stream")
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Range", rng)
	http.ServeContent(w, r, "rain.wma", time.Time{}, strings.NewReader("original"))
	return w.Result(), nil
}

func (s *wmaLibrary) MP3(_ context.Context, guid string, kbps, rate int, w io.Writer) (time.Duration, error) {
	s.conversions++
	if s.fail || guid != "rain" || kbps != 320 || rate != 48000 {
		return 0, io.ErrUnexpectedEOF
	}
	frame := make([]byte, 960)
	copy(frame, []byte{0xff, 0xfb, 0xe4, 0x64})
	frame[959] = byte(s.conversions)
	_, err := w.Write(bytes.Repeat(frame, 50))
	return s.short, err
}

func TestLibraryWMAUsesTheRequestedFileAndAccount(t *testing.T) {
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "library.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if err := st.SetSetting(ctx, library.SettingOrder, "navidrome,feiniu"); err != nil {
		t.Fatal(err)
	}
	fn := &wmaLibrary{twinServer: twinServer{kind: "feiniu", prefix: "fn:"}}
	nd := &twinServer{kind: "navidrome", prefix: "nd:"}
	log := slog.Default()
	lib := library.New(t.TempDir(), st, log)
	lib.Servers = []library.Server{fn, nd}
	s := stream.New("http://music.example.com", t.TempDir())
	s.MP3 = stream.NewMP3("", t.TempDir(), 1<<20)
	libraryStreams(lib, s, &feiniu.Manager{}, log)
	scope := &wmaScope{account: "first"}
	lib.CueCache = scope

	// A WMA codec can also be reported inside an ASF file.
	song := store.TrackRow{Path: "fn:rain", GUID: "rain", Format: "wma", FilePath: "rain.asf", Size: 8, SampleRate: 48000, DurationMS: 1200, Title: "雨", Artist: "云"}
	other := store.TrackRow{Path: "nd:other", GUID: "other", Format: "mp3", DurationMS: song.DurationMS, Title: song.Title, Artist: song.Artist}
	save := func() {
		t.Helper()
		if err := st.SaveTracks(ctx, 1, []store.TrackRow{other, song}, nil); err != nil {
			t.Fatal(err)
		}
		if err := lib.Load(ctx); err != nil {
			t.Fatal(err)
		}
	}
	save()
	if rows := lib.CopiesAt(song.Path); len(rows) != 2 || rows[0].Path != song.Path {
		t.Fatal(rows)
	}
	if err := st.SetSetting(ctx, api.CastMP3Setting, "1"); err != nil {
		t.Fatal(err)
	}
	m, err := castTrack(ctx, song, st, s, log)
	if err != nil || m.Type != "audio/x-ms-wma" || !strings.HasSuffix(m.URL, ".wma") || fn.conversions != 0 || fn.opens != 0 {
		t.Fatal(m, err, fn)
	}
	w := httptest.NewRecorder()
	r := httptest.NewRequest("GET", m.URL, nil)
	r.Header.Set("Range", "bytes=2-4")
	s.ServeHTTP(w, r)
	if w.Code != 206 || w.Body.String() != "igi" || w.Header().Get("Content-Range") != "bytes 2-4/8" || fn.opened != "rain" {
		t.Fatal(w.Code, w.Body.String(), w.Header(), fn)
	}
	old, _ := s.Remote(song.Path)
	play := func(want byte) {
		t.Helper()
		w := httptest.NewRecorder()
		err := s.SongHereAt(w, httptest.NewRequest("GET", "/", nil), song.Path, "", 320, false)
		if err != nil || w.Body.Len() != 48000 || w.Body.Bytes()[959] != want || !s.HasAt(song.Path, 320, false) {
			t.Fatal(err, w.Body.Len(), fn)
		}
	}
	play(1)
	play(1)
	scope.account = "second"
	if _, err := old(ctx, ""); err == nil || s.HasAt(song.Path, 320, false) {
		t.Fatal("original or compatibility copy crossed accounts")
	}
	play(2)
	song.AddedMS++
	save()
	play(3)
	song.FilePath = "new.asf"
	save()
	play(4)
	song.DurationMS = 3200
	save()
	if _, err := s.SongMP3(ctx, song.Path, "", time.Second); err == nil {
		t.Fatal("accepted missing frames without a reported missing piece")
	}
	fn.short = 2 * time.Second
	play(6)
	fn.short = 2300 * time.Millisecond
	song.DurationMS = 3500
	save()
	if _, err := s.SongMP3(ctx, song.Path, "", time.Second); err == nil {
		t.Fatal("accepted a missing piece longer than 2.1 seconds")
	}
	fn.short = 0
	fn.fail = true
	song.Size++
	save()
	open, _ := s.Remote(song.Path)
	if _, err := open(ctx, ""); err == nil {
		t.Fatal("unexpected original")
	}
	if _, err := s.SongMP3(ctx, song.Path, "", time.Second); err == nil || nd.opens != 0 || nd.conversions != 0 {
		t.Fatal("tried a different copy", err, nd)
	}

	// A later listing can turn the same GUID into a real cut. Even when
	// its cache is broken, neither the WMA nor a twin may take its place.
	fn.fail, scope.broken = false, true
	song.Format = "mp3"
	song.Cue = &media.Cue{Source: media.CueSource{Scope: scope.account, Format: "wma"}, CacheID: "cut", Version: "one"}
	save()
	opens, conversions := fn.opens, fn.conversions
	if _, err := s.SongContext(ctx, song.Path, "", time.Second); err == nil {
		t.Fatal("opened the album")
	}
	if _, err := s.SongMP3(ctx, song.Path, "", time.Second); err == nil || fn.opens != opens || fn.conversions != conversions || nd.conversions != 0 {
		t.Fatal(err, fn, nd)
	}
}
