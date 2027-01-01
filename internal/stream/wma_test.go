package stream

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const wmaSong = "fn:rain"

func wmaServer(t *testing.T, open Opener) *Server {
	t.Helper()
	s := New("http://music.example.com", "")
	s.RemotePrefixes = []string{"fn:"}
	s.Remote = func(rel string) (Opener, string) {
		if rel != wmaSong {
			t.Error("wrong copy", rel)
		}
		return open, ".wma"
	}
	s.MP3 = NewMP3("", t.TempDir(), 1<<20)
	return s
}

func wmaFrames(kbps int) []byte {
	frame := make([]byte, 144000*kbps/44100)
	copy(frame, []byte{0xff, 0xfb, map[int]byte{128: 0x90, 192: 0xb0, 320: 0xe0}[kbps], 0x64})
	return bytes.Repeat(frame, 40)
}

func TestWMAOriginalAndExplicitCompatibility(t *testing.T) {
	const original = "0123456789"
	var ranges []string
	s := wmaServer(t, func(_ context.Context, rng string) (*http.Response, error) {
		ranges = append(ranges, rng)
		w := httptest.NewRecorder()
		w.Header().Set("Content-Type", "audio/mpeg")
		r := httptest.NewRequest("GET", "/", nil)
		r.Header.Set("Range", rng)
		http.ServeContent(w, r, "rain.wma", time.Time{}, strings.NewReader(original))
		return w.Result(), nil
	})
	conversions := 0
	s.Transcode = func(_ context.Context, rel string, kbps int, w io.Writer) error {
		conversions++
		if rel != wmaSong {
			t.Error(rel)
		}
		_, err := w.Write(wmaFrames(kbps))
		return err
	}
	// A previous format at this GUID may still have a plain remote cache entry.
	if _, err := s.MP3.Make(t.Context(), wmaSong, func(_ context.Context, tmp string) error {
		return os.WriteFile(tmp, wmaFrames(128), 0o600)
	}, nil); err != nil {
		t.Fatal(err)
	}
	h, err := s.Song(wmaSong, "雨", time.Second)
	if err != nil || !strings.HasSuffix(h.Path, ".wma") || TypeOf(h.URL) != "audio/x-ms-wma" ||
		h.Lossless() || Lossless(".wma") || CastFormat("wma") || h.Seekable() {
		t.Fatal(h, err)
	}
	if _, err := s.mp3Of(t.Context(), wmaSong); !errors.Is(err, ErrNotLossless) || len(ranges) != 0 || conversions != 0 {
		t.Fatal("unexpected preload", err, ranges, conversions)
	}
	for _, tc := range []struct {
		here             bool
		method, rng      string
		code             int
		body, size, span string
	}{
		{false, "HEAD", "", 200, "", "10", ""},
		{false, "GET", "bytes=3-5", 206, "345", "3", "bytes 3-5/10"},
		{true, "GET", "bytes=-4", 206, "6789", "4", "bytes 6-9/10"},
		{true, "GET", "bytes=10-", 416, "", "", "bytes */10"},
	} {
		w := httptest.NewRecorder()
		r := httptest.NewRequest(tc.method, h.Path, nil)
		r.Header.Set("Range", tc.rng)
		if tc.here {
			if err := s.SongHere(w, r, wmaSong, "", true); err != nil {
				t.Fatal(err)
			}
		} else {
			s.ServeHTTP(w, r)
		}
		if len(ranges) == 0 || w.Code != tc.code || w.Body.String() != tc.body || w.Header().Get("Content-Type") != "audio/x-ms-wma" ||
			w.Header().Get("Content-Range") != tc.span || w.Header().Get("Content-Length") != tc.size || ranges[len(ranges)-1] != tc.rng {
			t.Fatal(tc, w.Code, w.Header(), w.Body.String(), ranges)
		}
	}
	if len(ranges) != 4 || conversions != 0 || s.HasAt(wmaSong, 320, false) {
		t.Fatal(ranges, conversions)
	}

	mp3, err := s.SongMP3(t.Context(), wmaSong, "雨", time.Second)
	if err != nil || !strings.HasSuffix(mp3.Path, ".mp3") || mp3.Lossless() || !mp3.Seekable() {
		t.Fatal(mp3, err)
	}
	w := httptest.NewRecorder()
	s.ServeHTTP(w, httptest.NewRequest("GET", mp3.Path, nil))
	if w.Header().Get("Content-Type") != "audio/mpeg" || !bytes.Equal(w.Body.Bytes(), wmaFrames(320)) ||
		!s.HasAt(wmaSong, 320, false) || s.HasAt(wmaSong, 192, false) {
		t.Fatal(w.Header(), w.Body.Len())
	}
	for _, kbps := range []int{320, 192, 320} {
		r := httptest.NewRequest("GET", "/", nil)
		r.Header.Set("Range", "bytes=0-7")
		w := httptest.NewRecorder()
		err := s.SongHereAt(w, r, wmaSong, "", kbps, false)
		if err != nil || w.Code != 206 || w.Header().Get("Content-Type") != "audio/mpeg" || !bytes.Equal(w.Body.Bytes(), wmaFrames(kbps)[:8]) {
			t.Fatal(kbps, err, w.Code, w.Header(), w.Body.Bytes())
		}
	}
	w = httptest.NewRecorder()
	w.Header().Set("Content-Disposition", "attachment")
	err = s.SongHere(w, httptest.NewRequest("GET", "/", nil), wmaSong, "", false)
	if err != nil || conversions != 2 || len(ranges) != 5 || w.Body.String() != original || w.Header().Get("Content-Type") != "audio/x-ms-wma" {
		t.Fatal(err, conversions, ranges, w.Header(), w.Body.String())
	}
}

func TestWMAETagFollowsTheOpenedCopy(t *testing.T) {
	s := wmaServer(t, func(context.Context, string) (*http.Response, error) {
		t.Error("read original to validate the copy")
		return nil, io.EOF
	})
	first := wmaFrames(320)
	s.Transcode = func(_ context.Context, _ string, _ int, w io.Writer) error {
		_, err := w.Write(first)
		return err
	}
	h, err := s.SongMP3(t.Context(), wmaSong, "", time.Second)
	if err != nil {
		t.Fatal(err)
	}
	w := httptest.NewRecorder()
	s.ServeHTTP(w, httptest.NewRequest("HEAD", h.Path, nil))
	old := w.Header().Get("ETag")
	if w.Code != 200 || old == "" || w.Body.Len() != 0 {
		t.Fatal(w.Code, w.Header())
	}

	// The prepared path is reused before the next open, even with the same
	// size and timestamp. A tag from preparation must not follow the path.
	path := h.it.path
	fi, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	next := bytes.Clone(first)
	next[len(next)/2+19]++
	if err := os.WriteFile(path+".new", next, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path+".new", fi.ModTime(), fi.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".new", path); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", h.Path, nil)
	r.Header.Set("Range", "bytes=-64")
	r.Header.Set("If-Range", old)
	w = httptest.NewRecorder()
	s.ServeHTTP(w, r)
	tag := w.Header().Get("ETag")
	if w.Code != 200 || tag == "" || tag == old || !bytes.Equal(w.Body.Bytes(), next) {
		t.Fatal(w.Code, w.Header(), w.Body.Len())
	}

	// Reopening the disk cache must recover the same tag without encoding.
	s.MP3 = NewMP3("", s.MP3.Where(), 1<<20)
	s.Transcode = nil
	r.Header.Set("If-Range", tag)
	w = httptest.NewRecorder()
	err = s.SongHereAt(w, r, wmaSong, "", 320, false)
	if err != nil || w.Code != 206 || w.Header().Get("ETag") != tag || !bytes.Equal(w.Body.Bytes(), next[len(next)-64:]) {
		t.Fatal(err, w.Code, w.Header(), w.Body.Len())
	}
}

func TestWMARejectsFailedOrIncompleteMP3(t *testing.T) {
	for _, tc := range []struct {
		name string
		data []byte
		err  error
	}{
		{"original", []byte("\x30\x26\xb2\x75\x8e\x66\xcf\x11"), nil},
		{"tag only", []byte("ID3"), nil},
		{"wrong rate", wmaFrames(192), nil},
		{"partial frame", wmaFrames(320)[:1200], nil},
		{"short decode", wmaFrames(320)[:1044], nil},
		{"failed after write", wmaFrames(320), io.ErrUnexpectedEOF},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := wmaServer(t, func(context.Context, string) (*http.Response, error) {
				t.Error("fell back to original")
				return nil, io.EOF
			})
			s.OriginalFile = func(string) OriginalFile { return OriginalFile{Version: "one", Size: 8, Duration: time.Second} }
			s.Transcode = func(_ context.Context, _ string, _ int, w io.Writer) error {
				_, _ = w.Write(tc.data)
				return tc.err
			}
			w := httptest.NewRecorder()
			if err := s.SongHereAt(w, httptest.NewRequest("GET", "/", nil), wmaSong, "", 320, false); err == nil || w.Body.Len() != 0 {
				t.Fatal(err, w.Body.Len())
			}
			if h, err := s.SongMP3(t.Context(), wmaSong, "", time.Second); err == nil || h != nil || s.HasAt(wmaSong, 320, false) {
				t.Fatal(h, err)
			}
			if files, err := os.ReadDir(s.MP3.Where()); err != nil || len(files) != 0 {
				t.Fatal(files, err)
			}
		})
	}
}

func TestWMAFFmpegFallbackOnlyFromCompleteOriginal(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "frames"), wmaFrames(320), 0o600); err != nil {
		t.Fatal(err)
	}
	// Synthetic encoder. Even a truncated input can produce complete frames.
	encoder := filepath.Join(dir, "ffmpeg")
	const script = `#!/bin/sh
for out in "$@"; do :; done
cat >/dev/null
cat "$(dirname "$0")/frames" > "$out"
`
	if err := os.WriteFile(encoder, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name, body, span string
		status           int
		ok               bool
	}{
		{"full", "original", "", 200, true},
		{"truncated", "orig", "", 200, false},
		{"range", "original", "bytes 0-7/24", 206, false},
		{"refused", "original", "", 416, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			opens, calls := 0, 0
			s := wmaServer(t, func(_ context.Context, rng string) (*http.Response, error) {
				opens++
				if rng != "" {
					t.Error(rng)
				}
				resp := &http.Response{StatusCode: tc.status, ContentLength: 8, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(tc.body))}
				if tc.span != "" {
					resp.Header.Set("Content-Range", tc.span)
				}
				return resp, nil
			})
			s.MP3.FFmpeg = encoder
			s.OriginalFile = func(string) OriginalFile { return OriginalFile{Version: "one", Size: 8, Duration: time.Second} }
			s.Transcode = func(_ context.Context, _ string, _ int, w io.Writer) error {
				calls++
				_, _ = io.WriteString(w, "partial")
				return io.ErrUnexpectedEOF
			}
			w := httptest.NewRecorder()
			err := s.SongHereAt(w, httptest.NewRequest("GET", "/", nil), wmaSong, "", 320, false)
			if (err == nil) != tc.ok || s.HasAt(wmaSong, 320, false) != tc.ok || calls != 1 || opens != 1 {
				t.Fatal(err, calls, opens)
			}
			if tc.ok {
				if !bytes.Equal(w.Body.Bytes(), wmaFrames(320)) {
					t.Fatal("partial output leaked into fallback")
				}
				if _, err := s.SongMP3(t.Context(), wmaSong, "", time.Second); err != nil || opens != 1 || calls != 1 {
					t.Fatal(err, opens, calls)
				}
			} else if w.Body.Len() != 0 {
				t.Fatal("delivered a failed conversion")
			}
		})
	}
}

func TestWMAChangeDuringConversionCannotPopulateEitherCache(t *testing.T) {
	s := wmaServer(t, func(context.Context, string) (*http.Response, error) {
		t.Error("opened another original")
		return nil, io.EOF
	})
	s.MP3.FFmpeg = "unused"
	version := "old"
	s.OriginalFile = func(string) OriginalFile { return OriginalFile{Version: version, Size: 8, Duration: time.Second} }
	s.Transcode = func(_ context.Context, _ string, _ int, w io.Writer) error {
		version = "new"
		_, err := w.Write(wmaFrames(320))
		return err
	}
	if h, err := s.SongMP3(t.Context(), wmaSong, "", time.Second); err == nil || h != nil || s.HasAt(wmaSong, 320, false) {
		t.Fatal(h, err)
	}
	version = "old"
	if s.HasAt(wmaSong, 320, false) {
		t.Fatal("cached under the previous version")
	}
}

func TestWMACancelledRequestStartsNoConversion(t *testing.T) {
	s := wmaServer(t, func(context.Context, string) (*http.Response, error) {
		t.Error("opened the original after cancellation")
		return nil, io.EOF
	})
	s.MP3.FFmpeg = "unused"
	s.Transcode = func(context.Context, string, int, io.Writer) error {
		t.Error("started conversion after cancellation")
		return io.ErrUnexpectedEOF
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if h, err := s.SongMP3(ctx, wmaSong, "", time.Second); h != nil || !errors.Is(err, context.Canceled) {
		t.Fatal(h, err)
	}
}

// A local encoder stub only accepts a file and produces synthetic frames.
func folderWMAStream(t *testing.T, frames []byte, after string) (*Server, string) {
	t.Helper()
	dir, music := t.TempDir(), t.TempDir()
	const rel = "rain.WMA"
	if err := os.WriteFile(filepath.Join(music, rel), []byte("0123456789"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "frames"), frames, 0o600); err != nil {
		t.Fatal(err)
	}
	encoder := filepath.Join(dir, "ffmpeg")
	const script = `#!/bin/sh
set -eu
prev=""
for out in "$@"; do
  case "$prev" in -i) input="$out";; -c:a) codec="$out";; esac
  prev="$out"
done
[ -f "$input" ] && [ "$codec" = libmp3lame ] || exit 1
cat "$(dirname "$0")/frames" > "$out"
`
	if err := os.WriteFile(encoder, []byte(script+after), 0o755); err != nil {
		t.Fatal(err)
	}
	s := New("http://music.example.com", music)
	s.MP3 = NewMP3(encoder, t.TempDir(), 1<<20)
	s.OriginalFile = func(string) OriginalFile {
		t.Error("looked up a local file on the server")
		return OriginalFile{}
	}
	s.Transcode = func(context.Context, string, int, io.Writer) error {
		t.Error("requested a remote conversion")
		return io.EOF
	}
	return s, rel
}

func TestFolderWMAOriginalAndCompatibility(t *testing.T) {
	frames := wmaFrames(320)
	s, rel := folderWMAStream(t, frames, "")
	copies := 0
	s.MP3.Grew = func() { copies++ }
	h, err := s.SongContext(t.Context(), rel, "", time.Second)
	if err != nil || !strings.HasSuffix(h.Path, ".wma") || h.Label != rel || h.Lossless() || h.Seekable() {
		t.Fatal(h, err)
	}
	if _, err := s.mp3Of(t.Context(), rel); !errors.Is(err, ErrNotLossless) {
		t.Fatal("lossless preload", err)
	}
	w := httptest.NewRecorder()
	s.ServeHTTP(w, httptest.NewRequest("HEAD", h.Path, nil))
	if w.Code != 200 || w.Header().Get("Content-Type") != "audio/x-ms-wma" || w.Header().Get("Content-Length") != "10" || w.Body.Len() != 0 {
		t.Fatal(w.Code, w.Header(), w.Body.Len())
	}
	r := httptest.NewRequest("GET", h.Path, nil)
	r.Header.Set("Range", "bytes=2-5")
	w = httptest.NewRecorder()
	s.ServeHTTP(w, r)
	if w.Code != 206 || w.Body.String() != "2345" || w.Header().Get("Content-Range") != "bytes 2-5/10" ||
		w.Header().Get("Content-Type") != "audio/x-ms-wma" || s.HasAt(rel, 320, false) || copies != 0 {
		t.Fatal(w.Code, w.Header(), w.Body.String(), copies)
	}
	mp3, err := s.SongMP3(t.Context(), rel, "", time.Second)
	if err != nil || !strings.HasSuffix(mp3.Path, ".mp3") || !mp3.Seekable() || mp3.Lossless() {
		t.Fatal(mp3, err)
	}
	w = httptest.NewRecorder()
	s.ServeHTTP(w, httptest.NewRequest("GET", mp3.Path, nil))
	if !bytes.Equal(w.Body.Bytes(), frames) || w.Header().Get("Content-Type") != "audio/mpeg" ||
		!s.HasAt(rel, 320, false) || s.HasAt(rel, 192, false) || s.HasAt(rel, 320, true) {
		t.Fatal(w.Header(), w.Body.Len())
	}
	w = httptest.NewRecorder()
	if err := s.SongHereAt(w, r, rel, "", 320, false); err != nil || w.Code != 206 || !bytes.Equal(w.Body.Bytes(), frames[2:6]) || copies != 1 {
		t.Fatal(err, w.Code, w.Body.Len(), copies)
	}
	w = httptest.NewRecorder()
	if err := s.SongHere(w, r, rel, "", true); err != nil || w.Code != 206 || w.Body.String() != "2345" ||
		w.Header().Get("Content-Type") != "audio/x-ms-wma" || w.Header().Get("Content-Length") != "4" {
		t.Fatal(err, w.Code, w.Header(), w.Body.String())
	}
	// Even a same-size file with the same timestamp in a different root needs its own copy.
	info, err := os.Stat(filepath.Join(s.MusicDir(), rel))
	if err != nil {
		t.Fatal(err)
	}
	s.SetMusicDir(t.TempDir())
	next := filepath.Join(s.MusicDir(), rel)
	if err := os.WriteFile(next, []byte("9876543210"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(next, info.ModTime(), info.ModTime()); err != nil || s.HasAt(rel, 320, false) {
		t.Fatal("reused the old folder", err)
	}
}

func TestFolderWMARejectsInvalidCompatibility(t *testing.T) {
	for _, tc := range []struct {
		name  string
		data  []byte
		after string
	}{
		{"no converter", nil, ""},
		{"original", []byte("0123456789"), ""},
		{"wrong rate", wmaFrames(192), ""},
		{"partial frame", wmaFrames(320)[:1200], ""},
		{"encoder failure", wmaFrames(320), "exit 1"},
		{"changed while encoding", wmaFrames(320), `printf x >> "$input"`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, rel := folderWMAStream(t, tc.data, tc.after)
			if tc.data == nil {
				s.MP3.FFmpeg = ""
			}
			if h, err := s.SongMP3(t.Context(), rel, "", time.Second); h != nil || err == nil {
				t.Fatal(h, err)
			}
			w := httptest.NewRecorder()
			if err := s.SongHereAt(w, httptest.NewRequest("GET", "/", nil), rel, "", 320, false); err == nil || w.Body.Len() != 0 || s.HasAt(rel, 320, false) {
				t.Fatal(err, w.Body.Len())
			}
			if files, err := os.ReadDir(s.MP3.Where()); err != nil || len(files) != 0 {
				t.Fatal(files, err)
			}
		})
	}
}
