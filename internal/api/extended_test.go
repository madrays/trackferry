package api

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/library"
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
	for ext, data := range dsdFixtures() {
		if err := os.WriteFile(filepath.Join(dir, "tone."+ext), data, 0600); err != nil {
			t.Fatal(err)
		}
		cases[ext] = nil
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
			if (ext == "dsf" || ext == "dff") && (row.Bits != 1 || row.SampleRate != 2822400) {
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
			handle, err := s.Stream.SongMP3(t.Context(), name, name, 0)
			if err != nil || !handle.Seekable() || handle.Duration < 3900e6 {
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
	index, pos := 0, int64(3456)
	if !s.checkPushQueue(w, 4, &index, &pos, "order", false, func(i int) int64 {
		if i == 3 {
			return 0
		}
		return tk.ID
	}) || skippedCount(w) != 3 || index != 3 || pos != 0 {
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

// ffmpeg can decode DSD but has no encoder. Alternate two pulse densities
// for about four seconds and pack the two channels as DSF blocks and DSDIFF.
func dsdFixtures() map[string][]byte {
	const rate, n = 2822400, 344 * 4096
	channel := bytes.Repeat(append(bytes.Repeat([]byte{0x5b}, 400), bytes.Repeat([]byte{0x54}, 400)...), n/800+1)[:n]
	var dsf bytes.Buffer
	dsf.WriteString("DSD ")
	for _, field := range []any{uint64(28), uint64(92 + 2*n), uint64(0), []byte("fmt "), uint64(52),
		[]uint32{1, 0, 2, 2, rate, 1}, uint64(n * 8), []uint32{4096, 0}, []byte("data"), uint64(12 + 2*n)} {
		if err := binary.Write(&dsf, binary.LittleEndian, field); err != nil {
			panic(err)
		}
	}
	interleaved := make([]byte, n*2)
	for i, b := range channel {
		interleaved[2*i], interleaved[2*i+1] = b, b
		if i%4096 == 0 {
			dsf.Write(channel[i : i+4096])
			dsf.Write(channel[i : i+4096])
		}
	}
	chunk := func(id string, payload ...[]byte) []byte {
		b := bytes.Join(payload, nil)
		return append(binary.BigEndian.AppendUint64([]byte(id), uint64(len(b))), b...)
	}
	prop := chunk("PROP", []byte("SND "), chunk("FS  ", binary.BigEndian.AppendUint32(nil, rate)), chunk("CHNL", []byte("\x00\x02SLFTSRGT")), chunk("CMPR", []byte("DSD \x03DSD")))
	dff := chunk("FRM8", []byte("DSD "), chunk("FVER", []byte{1, 5, 0, 0}), prop, chunk("DSD ", interleaved))
	return map[string][]byte{"dsf": dsf.Bytes(), "dff": dff}
}

func TestFirstRequestForEachFeiniuCut(t *testing.T) {
	s, _, _ := setupClientTestServer(t)
	var songs []feiniu.Song
	for i, name := range []string{"first", "middle", "last"} {
		sg := feiniu.Song{GUID: name, Title: name, Cue: true, TrackNo: i + 1, Duration: 2000}
		sg.Audio.Path = "all.ape"
		sg.Audio.Size = 100000000
		sg.Audio.SampleRate = 48000
		if i == 2 {
			sg.Duration = 0
		}
		songs = append(songs, sg)
	}
	var calls atomic.Int32
	var wrong, partial atomic.Bool
	nas := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reply := func(data any) { json.NewEncoder(w).Encode(map[string]any{"code": 0, "data": data}) }
		p := strings.TrimPrefix(r.URL.Path, "/music/api/v1")
		switch p {
		case "/track/list":
			reply(map[string]any{"total": len(songs), "list": songs})
		case "/track/transcode":
			calls.Add(1)
			var q struct {
				GUID string `json:"guid"`
			}
			if err := json.NewDecoder(r.Body).Decode(&q); err != nil {
				t.Error(err)
			}
			if wrong.Load() {
				reply(map[string]any{"status": "error", "errno": 8192})
				return
			}
			reply(map[string]any{"status": "success", "url": "/music/api/v1/cuts/" + q.GUID + "/index.m3u8"})
		case "/track/transcode/quit", "/track/transcode/heartbeat":
			reply(nil)
		default:
			for i, sg := range songs {
				base := "/cuts/" + sg.GUID + "/"
				switch p {
				case base + "index.m3u8":
					seconds := 1.92
					if partial.Load() {
						seconds = .192
					}
					fmt.Fprintf(w, "#EXTM3U\n#EXTINF:%.3f,\npart.m4s\n#EXT-X-ENDLIST\n", seconds)
					return
				case base + "part.m4s":
					frame := make([]byte, 960)
					copy(frame, []byte{0xff, 0xfb, 0xe4, 0x64, byte(i + 1)})
					b := binary.BigEndian.AppendUint32(nil, 76808)
					if partial.Load() {
						frame = bytes.Repeat(frame, 8)
						w.Write(append(append(binary.BigEndian.AppendUint32(nil, uint32(8+len(frame))), "mdat"...), frame...))
					} else {
						w.Write(append(append(b, "mdat"...), bytes.Repeat(frame, 80)...))
					}
					return
				}
			}
			t.Error("unexpected request", p)
			http.NotFound(w, r)
		}
	}))
	defer nas.Close()
	file := filepath.Join(t.TempDir(), "session.json")
	raw, _ := json.Marshal(feiniu.Session{Base: nas.URL, Token: "fake"})
	if err := os.WriteFile(file, raw, 0600); err != nil {
		t.Fatal(err)
	}
	fn, err := feiniu.NewManager(file)
	if err != nil {
		t.Fatal(err)
	}
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: fn}}
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 1<<20)
	s.Library.CueCache = &feiniu.CueCache{Manager: fn, MP3: s.Stream.MP3}
	fn.IndexedCue = s.Library.IsCue
	s.Stream.Media = s.Library.Media
	if err := s.Library.Scan(t.Context()); err != nil || calls.Load() != 0 {
		t.Fatal(err, calls.Load())
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for i, sg := range songs {
		row, ok := s.Library.ByPath("fn:" + sg.GUID)
		if !ok || s.Stream.PushError(row) != stream.ErrPending {
			t.Fatal(row)
		}
		path := fmt.Sprintf("%s/download/%d?originals=ape", clientAPI, row.ID)
		if i == 1 {
			wrong.Store(true)
			w := clientCall(h, "GET", path, token, "", nil, "")
			if w.Code != 502 || w.Header().Get("Content-Disposition") != "" {
				t.Fatal(w.Code, w.Header())
			}
			wrong.Store(false)
			partial.Store(true)
			w = clientCall(h, "GET", path, token, "", nil, "")
			pending, present := s.Library.Track(row.ID)
			if w.Code != 502 || !present || s.Stream.PushError(pending) != stream.ErrPending || !strings.Contains(w.Body.String(), feiniu.ErrCueLength.Error()) {
				t.Fatal(w.Code, w.Body, pending)
			}
			partial.Store(false)
		}
		w := clientCall(h, "GET", path, token, "", map[string]string{"Range": "bytes=4-7"}, "")
		next, _ := s.Library.Track(row.ID)
		if w.Code != 206 || w.Body.Len() != 4 || w.Body.Bytes()[0] != byte(i+1) || next.DurationMS != 1920 || next.Size != 76800 || s.Stream.PushError(next) != nil || w.Header().Get("ETag") != strconv.Quote(next.Cue.Version) {
			t.Fatal(i, w.Code, w.Header(), next)
		}
	}
	if calls.Load() != 5 {
		t.Fatal(calls.Load())
	}
}
