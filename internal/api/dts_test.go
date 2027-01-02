package api

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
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
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/library"
	"trackferry/internal/lists"
	"trackferry/internal/media"
	"trackferry/internal/stream"
)

// 512 samples per frame. The fake NAS uses the same frame layout as the
// decoder fixture. No encoder or decoder is required for these HTTP tests.
func dtsCore(count int) []byte {
	frame := make([]byte, 1792)
	copy(frame, []byte{0x7f, 0xfe, 0x80, 1, 0xfc, 0x3c, 0x6f, 0xf0, 0xb6, 0x60})
	return bytes.Repeat(frame, count)
}

func dtsCD(raw []byte, rate uint32) []byte {
	data := make([]byte, 0, len(raw)*8/7)
	for len(raw) >= 7 {
		var group uint64
		for _, b := range raw[:7] {
			group = group<<8 | uint64(b)
		}
		for _, shift := range []int{42, 28, 14, 0} {
			word := uint16(group>>shift) & 0x3fff
			if word&0x2000 != 0 {
				word |= 0xc000
			}
			data = binary.LittleEndian.AppendUint16(data, word)
		}
		raw = raw[7:]
	}
	head := []byte("RIFF....WAVEfmt \x10\x00\x00\x00\x01\x00\x02\x00")
	binary.LittleEndian.PutUint32(head[4:], uint32(len(data)+36))
	head = binary.LittleEndian.AppendUint32(head, rate)
	head = binary.LittleEndian.AppendUint32(head, rate*4)
	head = append(head, "\x04\x00\x10\x00data"...)
	head = binary.LittleEndian.AppendUint32(head, uint32(len(data)))
	return append(head, data...)
}

type dtsNAS struct {
	songs             []feiniu.Song
	body              map[string][]byte
	mp3               []byte
	opened, converted atomic.Int32
	interrupt         atomic.Bool
	manager           *feiniu.Manager
}

func setupDTS(t *testing.T, files map[string][]byte) (*Server, *dtsNAS) {
	t.Helper()
	s, _, _ := setupClientTestServer(t)
	f := &dtsNAS{body: files}
	frame := make([]byte, 960)
	copy(frame, []byte{0xff, 0xfb, 0xe4, 0x64})
	f.mp3 = bytes.Repeat(frame, 80)
	for guid, data := range files {
		sg := feiniu.Song{GUID: guid, Title: "晴空" + guid, Duration: 1920, Cue: guid == "cue"}
		sg.Audio.Path, sg.Audio.Size, sg.Audio.SampleRate, sg.Audio.Codec = guid+".dts", int64(len(data)), 48000, "DTS"
		if bytes.HasPrefix(data, []byte("RIFF")) {
			sg.Audio.Path = guid + ".wav"
		}
		f.songs = append(f.songs, sg)
	}
	nas := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reply := func(data any) { json.NewEncoder(w).Encode(map[string]any{"code": 0, "data": data}) }
		p := strings.TrimPrefix(r.URL.Path, "/music/api/v1")
		switch p {
		case "/track/list":
			if f.interrupt.Load() {
				if r.URL.Query().Get("page") != "1" {
					http.Error(w, "unavailable", http.StatusInternalServerError)
					return
				}
				reply(map[string]any{"total": len(f.songs) + 1, "list": f.songs})
				return
			}
			reply(map[string]any{"total": len(f.songs), "list": f.songs})
		case "/track/transcode":
			f.converted.Add(1)
			var q struct{ GUID string }
			if err := json.NewDecoder(r.Body).Decode(&q); err != nil {
				t.Error(err)
			}
			if q.GUID == "wrong" {
				reply(map[string]any{"status": "error", "errno": 8192})
				return
			}
			reply(map[string]any{"status": "success", "url": "/music/api/v1/cuts/" + q.GUID + "/index.m3u8"})
		case "/track/transcode/quit", "/track/transcode/heartbeat", "/user/logout":
			reply(nil)
		case "/track/stream":
			f.opened.Add(1)
			id := r.URL.Query().Get("guid")
			if id == "cue" || id == "wrong" || r.Header.Get("Range") != "" {
				t.Error("unguarded original", id)
			}
			w.Header().Set("Content-Type", "audio/wav")
			w.Write(f.body[id])
		default:
			switch {
			case strings.HasSuffix(p, "/index.m3u8"):
				fmt.Fprint(w, "#EXTM3U\n#EXTINF:1.92,\npart.m4s\n#EXT-X-ENDLIST\n")
			case strings.HasSuffix(p, "/part.m4s"):
				body := binary.BigEndian.AppendUint32(nil, uint32(8+len(f.mp3)))
				w.Write(append(append(body, "mdat"...), f.mp3...))
			default:
				http.NotFound(w, r)
			}
		}
	}))
	t.Cleanup(nas.Close)
	session := filepath.Join(t.TempDir(), "session.json")
	data, _ := json.Marshal(feiniu.Session{Base: nas.URL, Token: "fake"})
	if err := os.WriteFile(session, data, 0600); err != nil {
		t.Fatal(err)
	}
	fn, err := feiniu.NewManager(session)
	if err != nil {
		t.Fatal(err)
	}
	f.manager = fn
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: fn}}
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 32<<20)
	s.Library.CueCache = &feiniu.CueCache{Manager: fn, MP3: s.Stream.MP3}
	fn.IndexedCue = s.Library.IsCue
	s.Stream.Media = s.Library.Media
	s.Stream.SetBase("http://music.example.com")
	if err := s.Library.Scan(t.Context()); err != nil || f.converted.Load() != 0 || f.opened.Load() != 0 {
		t.Fatal(err)
	}
	return s, f
}

func TestFeiniuDTSOriginals(t *testing.T) {
	core := dtsCore(180)
	wave := dtsCD(core, 48000)
	s, nas := setupDTS(t, map[string][]byte{"dts": core, "dts-wav": wave, "cue": wave})
	raw, err := os.ReadFile("../../native-core/testdata/feiniu_dts.json")
	if err != nil {
		t.Fatal(err)
	}
	var choices []struct{ Source, Originals, Quality, Result string }
	if err := json.Unmarshal(raw, &choices); err != nil || len(choices) == 0 {
		t.Fatal(err)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for _, tc := range choices {
		t.Run(tc.Source+"_"+tc.Originals+"_"+tc.Quality, func(t *testing.T) {
			row, ok := s.Library.ByPath("fn:" + tc.Source)
			if !ok {
				t.Fatal(tc.Source)
			}
			format := tc.Source
			if format == "cue" {
				format = "mp3"
			}
			entry, tracks := clientListTracks([]lists.Entry{{Track: &row}})
			if s.clientTrackFrom(row).Format != format || tracks[0].Format != format || entry[0].Track.Format != format {
				t.Fatal("format", row)
			}
			id := strconv.FormatInt(row.ID, 10)
			query := "?quality=" + tc.Quality + "&originals=" + tc.Originals
			want := map[string][]byte{"dts": core, "wav": wave, "mp3": nas.mp3}[tc.Result]
			mime := "audio/vnd.dts"
			if tc.Result == "mp3" {
				mime = "audio/mpeg"
			}
			rec := clientCall(h, "GET", clientAPI+"/stream/"+id+query, token, "", nil, "")
			if rec.Header().Get(stream.DTSFallbackHeader) != "" {
				t.Fatal("marked a negotiated, non-fallback response", rec.Header())
			}
			tag := rec.Header().Get("ETag")
			if rec.Code != 200 || tag == "" || rec.Header().Get("Content-Type") != mime || !bytes.Equal(rec.Body.Bytes(), want) {
				t.Fatalf("stream %d %v %d, expected %d", rec.Code, rec.Header(), rec.Body.Len(), len(want))
			}
			info := httptest.NewRecorder()
			s.tech(info, httptest.NewRequest("GET", "/api/tech"+query+"&track="+id, nil))
			var tech techView
			if err := json.Unmarshal(info.Body.Bytes(), &tech); err != nil || !tech.Known ||
				(tech.Format == "mp3") != (tc.Result == "mp3") || tech.Cue != (tc.Source == "cue") ||
				tc.Source != "cue" && tech.OriginalFormat != format {
				t.Fatal(tech, err)
			}
			measured, _ := s.Library.Track(row.ID)
			mp3Tag := `"` + measured.Cue.Version + `"`
			if (tc.Result == "mp3") != (mp3Tag == tag) || measured.Cue.Version == "" {
				t.Fatal("wrong generation", tag, mp3Tag)
			}
			path := clientAPI + "/download/" + id + query
			rec = clientCall(h, "GET", path, token, "", map[string]string{"Range": "bytes=19-234", "If-Range": tag}, "")
			if rec.Code != 206 || !bytes.Equal(rec.Body.Bytes(), want[19:235]) || rec.Header().Get("ETag") != tag ||
				!strings.Contains(rec.Header().Get("Content-Disposition"), "."+tc.Result) {
				t.Fatal(rec.Code, rec.Header())
			}
			rec = clientCall(h, "HEAD", path, token, "", nil, "")
			if rec.Code != 200 || rec.Body.Len() != 0 || rec.Header().Get("Content-Length") != strconv.Itoa(len(want)) {
				t.Fatal(rec.Code, rec.Header())
			}
			rec = clientCall(h, "GET", path, token, "", map[string]string{"If-None-Match": tag}, "")
			if rec.Code != 304 {
				t.Fatal(rec.Code)
			}
			if tc.Result != "mp3" {
				rec = clientCall(h, "GET", path, token, "", map[string]string{"Range": "bytes=19-234", "If-Range": mp3Tag}, "")
				if rec.Code != 200 || !bytes.Equal(rec.Body.Bytes(), want) {
					t.Fatal("mixed resume", rec.Code)
				}
			}
			tv := httptest.NewRecorder()
			s.tvAudio(tv, httptest.NewRequest("GET", "/"+query+"&track="+id, nil))
			if !bytes.Equal(tv.Body.Bytes(), want) {
				t.Fatal("TV", tv.Code, tv.Body.Len())
			}
			web := httptest.NewRecorder()
			s.hereAudio(web, httptest.NewRequest("GET", "/?track="+id, nil))
			if !bytes.Equal(web.Body.Bytes(), nas.mp3) {
				t.Fatal("web", web.Code)
			}
			if _, err := nas.manager.Open(t.Context(), row.GUID, ""); !errors.Is(err, feiniu.ErrCue) {
				t.Fatal("guard", err)
			}
			device, err := s.Stream.Song(row.Path, row.Title, 0)
			if err != nil {
				t.Fatal(err)
			}
			speaker := httptest.NewRecorder()
			s.Stream.ServeHTTP(speaker, httptest.NewRequest("GET", device.URL, nil))
			if !bytes.Equal(speaker.Body.Bytes(), nas.mp3) {
				t.Fatal("speaker", speaker.Code)
			}
		})
	}
	if nas.opened.Load() != 2 || nas.converted.Load() != 3 {
		t.Fatal(nas.opened.Load(), nas.converted.Load())
	}
}

func TestFeiniuDTSRejectsUnverifiedOriginal(t *testing.T) {
	core := dtsCore(180)
	broken := bytes.Clone(core)
	clear(broken[len(core)/2 : len(core)/2+16])
	s, nas := setupDTS(t, map[string][]byte{
		"wrong": core, "album": dtsCore(360), "cut": core[:len(core)-1], "broken": broken,
		"pcm": append([]byte("RIFF"), make([]byte, 5000)...), "short": core,
	})
	nas.body["short"] = core[:len(core)/2]
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for guid := range nas.body {
		row, _ := s.Library.ByPath("fn:" + guid)
		path := fmt.Sprintf("%s/download/%d?originals=dts,dts-wav", clientAPI, row.ID)
		r := clientCall(h, "GET", path, token, "", nil, "")
		if guid == "wrong" {
			if r.Code != 502 || r.Header().Get("Content-Disposition") != "" || r.Header().Get("ETag") != "" {
				t.Fatal(guid, r.Code, r.Header())
			}
		} else if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), nas.mp3) || !strings.Contains(r.Header().Get("Content-Disposition"), ".mp3") {
			t.Fatal(guid, r.Code, r.Body.Len(), r.Header())
		}
	}
	if nas.opened.Load() != int32(len(nas.body)-1) {
		t.Fatal(nas.opened.Load())
	}
}

func TestFolderDTSWaveOriginalAndCompatibility(t *testing.T) {
	ff := stream.FindFFmpeg("")
	s, _, dir := setupClientTestServer(t)
	s.Stream.MP3 = stream.NewMP3(ff, t.TempDir(), 8<<20)
	core := dtsCore(180)
	if ff != "" {
		cmd := exec.CommandContext(t.Context(), ff, "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=311:sample_rate=44100:duration=4", "-ac", "2", "-strict", "-2", "-c:a", "dca", "-b:a", "1234800", "-f", "dts", "pipe:1")
		var err error
		core, err = cmd.Output()
		if err != nil {
			t.Fatal(err)
		}
	}
	wave := dtsCD(core, 44100)
	rate := 44100
	if ff == "" {
		rate = 48000
		wave = dtsCD(core, uint32(rate))
	}
	want := time.Duration(len(core)/1792*512) * time.Second / time.Duration(rate)
	for _, packed := range []bool{false, true} {
		file := core
		if packed {
			file = wave
		}
		if err := media.CheckDTS(bytes.NewReader(file), int64(len(file)), packed, want); err != nil {
			t.Fatal("frame validation", packed, err)
		}
	}
	for name, data := range map[string][]byte{"海岸.dts": core, "日出.wav": wave} {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for name, format := range map[string]string{"海岸.dts": "dts", "日出.wav": "dts-wav"} {
		row, ok := s.Library.ByPath(name)
		if !ok || row.Format != format || !stream.NeedsCopy(row) {
			t.Fatal(row)
		}
		file, _ := os.ReadFile(filepath.Join(dir, name))
		for _, action := range []string{"stream", "download"} {
			path := fmt.Sprintf("%s/%s/%d?quality=original&originals=%s", clientAPI, action, row.ID, format)
			r := clientCall(h, "GET", path, token, "", nil, "")
			if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), file) || r.Header().Get("Content-Type") != "audio/vnd.dts" ||
				action == "download" && !strings.Contains(r.Header().Get("Content-Disposition"), filepath.Ext(name)) {
				t.Fatal(name, r.Code, r.Header())
			}
		}
		if ff != "" {
			r := clientCall(h, "GET", fmt.Sprintf("%s/stream/%d", clientAPI, row.ID), token, "", nil, "")
			if r.Code != 200 || r.Header().Get("Content-Type") != "audio/mpeg" || !s.Stream.HasAt(name, 320, false) {
				t.Fatal(name, r.Code, r.Header(), r.Body.Len())
			}
		}
	}
}

func TestFeiniuDTSIdentityAndRebuild(t *testing.T) {
	core := dtsCore(180)
	s, nas := setupDTS(t, map[string][]byte{"one": core})
	row, _ := s.Library.ByPath("fn:one")
	h := s.Handler()
	token := issueTestClientToken(t, h)
	path := fmt.Sprintf("%s/download/%d?originals=dts", clientAPI, row.ID)
	get := func(headers map[string]string) *httptest.ResponseRecorder {
		return clientCall(h, "GET", path, token, "", headers, "")
	}
	first := get(nil)
	if !bytes.Equal(first.Body.Bytes(), core) {
		t.Fatal(first.Code)
	}
	// The file can be evicted independently of the measured single.
	cached, err := filepath.Glob(filepath.Join(s.Stream.MP3.Where(), "*.dts"))
	if err != nil || len(cached) != 1 {
		t.Fatal(cached, err)
	}
	if err := os.Remove(cached[0]); err != nil {
		t.Fatal(err)
	}
	changed := bytes.Clone(core)
	changed[len(core)-1]++
	nas.body["one"] = changed
	again := get(map[string]string{"If-Range": first.Header().Get("ETag"), "Range": "bytes=10-"})
	if again.Code != 200 || !bytes.Equal(again.Body.Bytes(), changed) || again.Header().Get("ETag") == first.Header().Get("ETag") {
		t.Fatal("stale resume", again.Code, again.Header())
	}
	original := nas.songs[0]
	cut := original
	cut.Cue = true
	for _, sameGUID := range []bool{true, false} {
		if !sameGUID {
			cut.GUID = "other"
		}
		nas.songs = []feiniu.Song{original, cut}
		if err := s.Library.Scan(t.Context()); err != nil {
			t.Fatal(err)
		}
		if err := s.Library.Load(t.Context()); err != nil {
			t.Fatal(err)
		}
		blocked := get(nil)
		// A conflicting listing temporarily blocks an existing original. A
		// stable shared path has no original to offer, so its MP3 is final.
		marker := ""
		if sameGUID {
			marker = "1"
		}
		if blocked.Code != 200 || !bytes.Equal(blocked.Body.Bytes(), nas.mp3) || blocked.Header().Get(stream.DTSFallbackHeader) != marker {
			t.Fatal("conflicting GUID or shared path", sameGUID, blocked.Code, blocked.Header())
		}
		nas.songs = []feiniu.Song{original}
		if err := s.Library.Scan(t.Context()); err != nil {
			t.Fatal(err)
		}
		if r := get(nil); !bytes.Equal(r.Body.Bytes(), changed) {
			t.Fatal("stable rescan", r.Code, r.Body.Len())
		}
	}
	if nas.converted.Load() != 1 || nas.opened.Load() != 2 {
		t.Fatal(nas.converted.Load(), nas.opened.Load())
	}
	if err := nas.manager.Logout(t.Context()); err != nil {
		t.Fatal(err)
	}
	if r := get(nil); r.Code != 502 || r.Header().Get("ETag") != "" || r.Header().Get("Content-Disposition") != "" {
		t.Fatal("original survived logout", r.Code, r.Header())
	}
}

func TestDTSPackingAndIncompleteFrames(t *testing.T) {
	raw := dtsCore(180)
	wav := dtsCD(raw, 48000)
	for _, file := range [][]byte{raw, wav[44:]} {
		for range 2 {
			if err := media.CheckDTS(bytes.NewReader(file), int64(len(file)), false, 1920*time.Millisecond); err != nil {
				t.Fatal(file[:4], err)
			}
			for i := 0; i < len(file); i += 2 {
				file[i], file[i+1] = file[i+1], file[i]
			}
		}
	}
	for _, bad := range [][]byte{wav[:len(wav)-4], append(bytes.Clone(wav), wav...), dtsCD(raw[:len(raw)-7], 48000)} {
		if err := media.CheckDTS(bytes.NewReader(bad), int64(len(bad)), true, 1920*time.Millisecond); err == nil {
			t.Fatal("partial or appended album", len(bad))
		}
	}
}

func TestOrdinaryWaveWithDtsSyncIsStillPCM(t *testing.T) {
	s, _, dir := setupClientTestServer(t)
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 1<<20)
	pcm := dtsCD(make([]byte, 1792*4), 44100)
	copy(pcm[44+100:], []byte{0xff, 0x1f, 0, 0xe8})
	if err := os.WriteFile(filepath.Join(dir, "钟声.wav"), pcm, 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	row, ok := s.Library.ByPath("钟声.wav")
	if !ok || row.Format != "wav" || stream.NeedsCopy(row) {
		t.Fatalf("PCM misidentified as %q", row.Format)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	for _, caps := range []string{"", "?originals=dts,dts-wav"} {
		r := clientCall(h, "GET", fmt.Sprintf("%s/stream/%d%s", clientAPI, row.ID, caps), token, "", nil, "")
		if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), pcm) {
			t.Fatal(r.Code, r.Header())
		}
	}
}

func TestDtsWaveZeroPadding(t *testing.T) {
	core := dtsCore(180)
	var frames []byte
	for len(core) > 0 {
		frames = append(frames, core[:1792]...)
		frames = append(frames, make([]byte, 256)...)
		core = core[1792:]
	}
	wave := dtsCD(make([]byte, 1792*182), 48000)
	copy(wave[44:], frames)
	check := func(data []byte, duration time.Duration) error {
		return media.CheckDTS(bytes.NewReader(data), int64(len(data)), true, duration)
	}
	if err := check(wave, 1920*time.Millisecond); err != nil {
		t.Fatal("slot and CD tail padding", err)
	}
	for _, pos := range []int{44 + 1792, 44 + 2048*20 + 1792, len(wave) - 1} {
		bad := bytes.Clone(wave)
		bad[pos] = 1
		if check(bad, 1920*time.Millisecond) == nil {
			t.Fatal("nonzero padding", pos)
		}
	}
	gap := bytes.Clone(wave)
	clear(gap[44+2048*10 : 44+2048*11])
	if check(gap, 1920*time.Millisecond) == nil {
		t.Fatal("missing packet masked by padding")
	}
	// Packed frames already occupy a complete slot. Erasing just one
	// frame is within the duration tolerance but is not alignment padding.
	packed := dtsCD(dtsCore(180), 48000)
	clear(packed[44+2048*10 : 44+2048*11])
	if check(packed, 1920*time.Millisecond) == nil {
		t.Fatal("accepted an entire missing DTS-CD frame")
	}
	if !errors.Is(check(wave, time.Second), media.ErrCueLength) {
		t.Fatal("wrong duration")
	}
	if media.CheckDTS(bytes.NewReader(frames), int64(len(frames)), false, 1920*time.Millisecond) == nil {
		t.Fatal("padding allowed on raw DTS")
	}
	s, _ := setupDTS(t, map[string][]byte{"padded": wave})
	row, _ := s.Library.ByPath("fn:padded")
	h := s.Handler()
	r := clientCall(h, "GET", fmt.Sprintf("%s/download/%d?originals=dts-wav", clientAPI, row.ID), issueTestClientToken(t, h), "", nil, "")
	if !bytes.Equal(r.Body.Bytes(), wave) {
		t.Fatal("original lost", r.Code, r.Header())
	}
}

func TestDTSFallbackHeadersAndVerifiedListing(t *testing.T) {
	core := dtsCore(180)
	s, nas := setupDTS(t, map[string][]byte{"one": core})
	row, _ := s.Library.ByPath("fn:one")
	h := s.Handler()
	token := issueTestClientToken(t, h)
	id := strconv.FormatInt(row.ID, 10)
	check := func(original bool) {
		t.Helper()
		path := clientAPI + "/stream/" + id + "?quality=original&originals=dts"
		w := clientCall(h, "GET", path, token, "", map[string]string{"Range": "bytes=0-31"}, "")
		want, format, marker := core, "dts", ""
		if !original {
			want, format, marker = nas.mp3, "mp3", "1"
		}
		if w.Code != 206 || w.Header().Get(stream.DTSFallbackHeader) != marker || !bytes.Equal(w.Body.Bytes(), want[:32]) {
			t.Fatal(format, w.Code, w.Header())
		}
		rec := httptest.NewRecorder()
		s.tech(rec, httptest.NewRequest("GET", "/api/tech?track="+id+"&originals=dts", nil))
		var v techView
		if err := json.Unmarshal(rec.Body.Bytes(), &v); err != nil || v.Format != format {
			t.Fatal(v, err)
		}
		tv := httptest.NewRecorder()
		s.tvAudio(tv, httptest.NewRequest("GET", "/?track="+id+"&originals=opus,dts,dts-wav", nil))
		if tv.Header().Get(stream.DTSFallbackHeader) != marker || !bytes.Equal(tv.Body.Bytes(), want) {
			t.Fatal("TV", tv.Header())
		}
	}
	// A temporary truncated response is playable as MP3 but cannot occupy an original cache key.
	nas.body["one"] = core[:len(core)-7]
	check(false)
	nas.body["one"] = core
	check(true)
	nas.interrupt.Store(true)
	if err := s.Library.Scan(t.Context()); err == nil {
		t.Fatal("expected interrupted listing")
	}
	check(true)
	// A contradictory page must immediately revoke the old permission.
	original := nas.songs[0]
	nas.songs[0].Cue = true
	if err := s.Library.Scan(t.Context()); err == nil {
		t.Fatal("expected interrupted listing")
	}
	check(false)
	nas.songs[0] = original
	if err := s.Library.Scan(t.Context()); err == nil {
		t.Fatal("expected interrupted listing")
	}
	check(false)
	nas.interrupt.Store(false)
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	check(true)
}

func TestSharedFeiniuDTSIsCacheableForTVAndCar(t *testing.T) {
	wave := dtsCD(dtsCore(180), 48000)
	s, nas := setupDTS(t, map[string][]byte{"first": wave, "second": wave})
	for i := range nas.songs {
		nas.songs[i].Audio.Path = "shared.wav"
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	for _, song := range nas.songs {
		row, ok := s.Library.ByPath("fn:" + song.GUID)
		if !ok || row.Cue == nil || s.clientTrackFrom(row).Format != "mp3" {
			t.Fatal("shared track", row)
		}
		query := fmt.Sprintf("/?track=%d&originals=opus,dts,dts-wav", row.ID)
		for _, offset := range []int{0, 67} {
			r := httptest.NewRequest("GET", query, nil)
			if offset > 0 {
				r.Header.Set("Range", fmt.Sprintf("bytes=%d-", offset))
			}
			rec := httptest.NewRecorder()
			s.tvAudio(rec, r)
			if rec.Header().Get(stream.DTSFallbackHeader) != "" || rec.Header().Get("Content-Type") != "audio/mpeg" ||
				rec.Header().Get("ETag") == "" || !bytes.Equal(rec.Body.Bytes(), nas.mp3[offset:]) {
				t.Fatal("shared MP3 must be usable for preload and offline storage", rec.Code, rec.Header())
			}
		}
	}
	if nas.opened.Load() != 0 {
		t.Fatal("requested a shared original")
	}
}
