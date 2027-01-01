package api

import (
	"bytes"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestExtendedLocalPlayback(t *testing.T) {
	ff := stream.FindFFmpeg("")
	if ff == "" {
		t.Skip("integration test requires ffmpeg")
	}
	s, _, dir := setupClientTestServer(t)
	s.Stream.MP3 = stream.NewMP3(ff, t.TempDir(), 32<<20)
	s.Stream.SetBase("http://music.example.com")
	s.Library.Inspector = s.Stream.MP3
	s.Stream.Media = s.Library.Media
	cases := map[string][]string{"wv": {"-c:a", "wavpack"}, "aiff": {"-c:a", "pcm_s16be"}, "aif": {"-c:a", "pcm_s16be"}, "opus": {"-c:a", "libopus"}, "tta": {"-c:a", "tta"}, "dts": {"-strict", "-2", "-c:a", "dca"}, "alac": {"-c:a", "alac", "-f", "ipod"}}
	for ext, args := range cases {
		path := filepath.Join(dir, "tone."+ext)
		cmd := exec.CommandContext(t.Context(), ff, append(append([]string{"-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=528:duration=4", "-ac", "2", "-metadata", "title=点播" + ext, "-metadata", "artist=测试", "-metadata", "lyrics=[00:01]山谷"}, args...), path)...)
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatal(ext, err, string(out))
		}
	}
	data, err := os.ReadFile(filepath.Join(dir, "tone.wv"))
	if err != nil {
		t.Fatal(err)
	}
	reads := 0
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { reads++; w.Write(data) }))
	defer remote.Close()
	for file, target := range map[string]string{"pointer.strm": "tone.wv", "cloud.wv.strm": remote.URL + "/file"} {
		if err := os.WriteFile(filepath.Join(dir, file), []byte(target), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Library.Scan(t.Context()); err != nil || reads != 0 {
		t.Fatal(err, reads)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	cases["pointer.strm"] = nil
	cases["cloud.wv.strm"] = nil
	for ext := range cases {
		t.Run(ext, func(t *testing.T) {
			name := "tone." + ext
			if strings.HasSuffix(ext, ".strm") {
				name = ext
				ext = "wv"
			}
			row, ok := s.Library.ByPath(name)
			if !ok || row.Format != ext || !stream.NeedsCopy(row) {
				t.Fatal(row)
			}
			if ext == "wv" && name == "tone.wv" {
				lyrics, err := s.Library.Lyrics(row.Path)
				if err != nil || !strings.Contains(lyrics, "山谷") || row.Title != "点播wv" || row.DurationMS < 3900 {
					t.Fatal(row, lyrics, err)
				}
			}
			id := strconv.FormatInt(row.ID, 10)
			get := func(path string, headers map[string]string) *httptest.ResponseRecorder {
				return clientCall(h, "GET", clientAPI+path, token, "", headers, "")
			}
			raw, _ := os.ReadFile(filepath.Join(dir, "tone."+ext))
			r := get("/download/"+id+"?originals="+ext, nil)
			if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), raw) || !strings.Contains(r.Header().Get("Content-Disposition"), "."+ext) {
				t.Fatal("original", r.Code, r.Header(), r.Body.Len(), len(raw))
			}
			play := get("/stream/"+id+"?quality=original", nil)
			if play.Code != 200 || play.Header().Get("Content-Type") != "audio/mpeg" || play.Body.Len() < 120000 {
				t.Fatal(play.Code, play.Header(), play.Body.Len(), string(play.Body.Bytes()[:min(120, play.Body.Len())]))
			}
			tag := play.Header().Get("ETag")
			copy := get("/download/"+id, map[string]string{"Range": "bytes=1000-1999", "If-Range": tag})
			if tag == "" || tag == r.Header().Get("ETag") || copy.Code != 206 || !strings.Contains(copy.Header().Get("Content-Disposition"), ".mp3") || !bytes.Equal(copy.Body.Bytes(), play.Body.Bytes()[1000:2000]) {
				t.Fatal(copy.Code, copy.Header())
			}
			cmd := exec.CommandContext(t.Context(), ff, "-loglevel", "error", "-i", "pipe:0", "-f", "s16le", "pipe:1")
			cmd.Stdin = bytes.NewReader(play.Body.Bytes())
			pcm, err := cmd.Output()
			if err != nil || len(pcm) < 600000 || bytes.Count(pcm, []byte{0}) == len(pcm) {
				t.Fatal("silent", len(pcm), err)
			}
			handle, err := s.Stream.SongMP3(t.Context(), name, name, 4e9)
			if err != nil || !handle.Seekable() {
				t.Fatal(handle, err)
			}
			if _, _, err = handle.Resume(t.Context(), 2e9); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestExtendedWithoutConverter(t *testing.T) {
	s, _, dir := setupClientTestServer(t)
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 0)
	for _, ext := range []string{"ape", "wv", "dsf", "dff", "mpc", "tta", "tak", "aiff", "aif", "opus", "dts", "ape.strm"} {
		file := "sample." + ext
		if err := os.WriteFile(filepath.Join(dir, file), []byte("sample.ape"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for _, ext := range []string{"ape", "wv", "dsf", "dff", "mpc", "tta", "tak", "aiff", "aif", "opus", "dts", "ape.strm"} {
		row, ok := s.Library.ByPath("sample." + ext)
		if !ok || s.Stream.PushError(row) != stream.ErrUnsupported {
			t.Fatal(row)
		}
		path := fmt.Sprintf("%s/stream/%d", clientAPI, row.ID)
		if w := clientCall(h, "GET", path, token, "", nil, ""); w.Code != 502 || !strings.Contains(w.Body.String(), "ffmpeg") {
			t.Fatal(w.Code, w.Body)
		}
		if w := clientCall(h, "GET", path+"?originals=wrong,"+row.Format, token, "", nil, ""); w.Code != 200 || w.Body.String() != "sample.ape" {
			t.Fatal(row.Path, w.Code, w.Body)
		}
	}
}

func TestExtendedPushEntrypoints(t *testing.T) {
	s, sp, h, admin, key := haServer(t)
	ctx := t.Context()
	if err := os.WriteFile(filepath.Join(s.Config.MusicDir, "song.ape"), []byte("test"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 0)
	tk, _ := s.Library.ByPath("song.ape")
	if tk.ID == 0 {
		t.Fatal("not listed")
	}
	id := strconv.FormatInt(tk.ID, 10)
	for _, tc := range []struct{ path, auth, body string }{
		{"/api/ha/speakers/d1/play", key, `{"id":"track?track=` + id + `"}`},
		{"/api/devices/d1/play", admin, `{"source":"track","track_id":` + id + `}`},
		{"/api/devices/d1/play", admin, `{"source":"track","next":true,"track_id":` + id + `}`},
		{"/api/devices/d1/play", admin, `{"source":"songs","list":"测试","songs":[{"track_id":` + id + `}]}`},
		{"/api/alarms/prepare", admin, `{"source_kind":"track","source_ref":"{\"track_id\":` + id + `}"}`},
	} {
		code, out := ask(t, h, "POST", tc.path, tc.auth, []byte(tc.body))
		if code != 409 || out["message"] != stream.ErrUnsupported.Error() {
			t.Error(tc.path, code, out)
		}
	}
	for _, dev := range []string{"dlna-demo", "cast-demo"} {
		req := httptest.NewRequest("POST", "/", strings.NewReader(`{"action":"load","items":[{"id":`+id+`}]}`))
		req.SetPathValue("id", dev)
		w := httptest.NewRecorder()
		s.tvCommand(w, req)
		if w.Code != 409 || !strings.Contains(w.Body.String(), "ffmpeg") {
			t.Error(dev, w.Code, w.Body)
		}
	}
	w := httptest.NewRecorder()
	if !s.checkPushQueue(w, 4, 0, false, func(i int) int64 {
		if i == 3 {
			return 0
		}
		return tk.ID
	}) || skippedCount(w) != 3 {
		t.Fatal(w.Header())
	}
	if _, _, err := s.speakerTestSong(ctx, store.Device{}, tk); err != stream.ErrUnsupported {
		t.Fatal(err)
	}
	sp.mu.Lock()
	defer sp.mu.Unlock()
	if len(sp.got) != 0 {
		t.Fatal("unexpected playback")
	}
}
