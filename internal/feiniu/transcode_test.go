package feiniu

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

// frame is one MPEG-1 layer III frame of silence-ish bytes at rate and kbps.
func frame(rate, kbps int) []byte {
	h := []byte{0xff, 0xfb, byte(map[int]int{128: 9, 192: 11, 320: 14}[kbps] << 4), 0x64}
	if rate == 48000 {
		h[2] |= 0x04
	}
	b := make([]byte, 144*kbps*1000/rate)
	copy(b, h)
	return b
}

func box(typ string, body []byte) []byte {
	b := binary.BigEndian.AppendUint32(nil, uint32(8+len(body)))
	return append(append(b, typ...), body...)
}

// converter is a fake 飞牛 conversion of pieces of n frames each.
type converter struct {
	rate   int
	pieces []int
	hang   map[int]bool // pieces it never answers
	lost   map[int]bool // pieces it does not have
	lie    float64      // added to every piece's stated length
	junk   bool
	kbps   int // the rate it converts to; 0: the one asked for

	serveHLS     func(http.ResponseWriter, string) bool // optional replacement for a file
	startError   bool
	interrupted  bool
	stallBody    bool
	pause        chan struct{}
	resume       chan struct{}
	raw          []byte
	mu           sync.Mutex
	starts       int
	startedGUIDs []string
	originals    int
	asked        []string
	quit         bool
	started      map[string]any
	audio        bytes.Buffer
}

func (f *converter) serve(t *testing.T) *Manager {
	reply := func(w http.ResponseWriter, data any) {
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{"code": 0, "msg": "", "data": data})
	}
	sec := 1152 / float64(f.rate)
	mux := http.NewServeMux()
	mux.HandleFunc("POST /music/api/v1/track/transcode", func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		f.starts++
		f.started = nil
		json.NewDecoder(r.Body).Decode(&f.started)
		if g, _ := f.started["guid"].(string); g != "" {
			f.startedGUIDs = append(f.startedGUIDs, g)
		}
		f.mu.Unlock()
		if f.startError {
			json.NewEncoder(w).Encode(map[string]any{"code": 8192})
			return
		}
		reply(w, map[string]any{"status": "success", "url": "/music/api/v1/track/hls/g1/preset.m3u8", "hlsTime": 2})
	})
	mux.HandleFunc("GET /music/api/v1/track/stream", func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		f.originals++
		f.mu.Unlock()
		w.Write([]byte("fLaC whole album"))
	})
	mux.HandleFunc("GET /music/api/v1/lyric/list", func(w http.ResponseWriter, r *http.Request) {
		reply(w, map[string]any{"list": []map[string]string{{"content": "single lyric"}}})
	})
	mux.HandleFunc("GET /music/api/v1/track/list", func(w http.ResponseWriter, r *http.Request) {
		reply(w, map[string]any{"list": []Song{{GUID: "g1", Cue: true}}, "total": 1})
	})
	mux.HandleFunc("POST /music/api/v1/track/transcode/quit", func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		f.quit = true
		f.mu.Unlock()
		reply(w, nil)
	})
	mux.HandleFunc("POST /music/api/v1/track/transcode/heartbeat", func(w http.ResponseWriter, r *http.Request) { reply(w, nil) })
	mux.HandleFunc("GET /music/api/v1/track/hls/g1/{name}", func(w http.ResponseWriter, r *http.Request) {
		name := r.PathValue("name")
		f.mu.Lock()
		f.asked = append(f.asked, name)
		f.mu.Unlock()
		if f.serveHLS != nil && f.serveHLS(w, name) {
			return
		}
		if name == "preset.m3u8" {
			var b strings.Builder
			b.WriteString("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MAP:URI=\"init.mp4\"\n")
			for i, n := range f.pieces {
				fmt.Fprintf(&b, "#EXTINF:%f,\n%05d.m4s\n", float64(n)*sec+f.lie, i)
			}
			b.WriteString("#EXT-X-ENDLIST\n")
			w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
			w.Write([]byte(b.String()))
			return
		}
		var i int
		fmt.Sscanf(name, "%05d.m4s", &i)
		if f.pause != nil && i == 0 {
			select {
			case f.pause <- struct{}{}:
			case <-r.Context().Done():
				return
			}
			select {
			case <-f.resume:
			case <-r.Context().Done():
				return
			}
		}
		if f.stallBody && i == 1 {
			w.Write([]byte("partial body"))
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			return
		}
		if f.interrupted && i == 1 {
			w.Header().Set("Content-Length", "8000")
			w.Write([]byte("short"))
			return
		}
		if f.raw != nil {
			w.Write(f.raw)
			return
		}
		if f.hang[i] {
			<-r.Context().Done()
			return
		}
		if f.lost[i] || i >= len(f.pieces) {
			http.Error(w, "gone", http.StatusGatewayTimeout)
			return
		}
		f.mu.Lock()
		kbps := f.kbps
		if kbps == 0 {
			out, _ := f.started["output"].(map[string]any)
			b, _ := out["bitrate"].(float64)
			kbps = int(b)
		}
		f.mu.Unlock()
		var audio []byte
		for range f.pieces[i] {
			audio = append(audio, frame(f.rate, kbps)...)
		}
		if f.junk && i == 1 {
			audio = append(audio, 1, 2, 3)
		}
		f.mu.Lock()
		f.audio.Write(audio)
		f.mu.Unlock()
		w.Header().Set("Content-Type", "video/iso.segment")
		w.Write(append(append(box("styp", []byte("msdh")), box("moof", make([]byte, 16))...), box("mdat", audio)...))
	})
	s := httptest.NewTLSServer(mux)
	t.Cleanup(s.Close)
	return &Manager{cl: newClient(s.URL, "tok", ""), ses: &Session{Base: s.URL}, lyrics: make(map[string]string)}
}

func TestTranscodedPiecesBecomeOneMP3(t *testing.T) {
	f := &converter{rate: 44100, pieces: []int{77, 76, 20}}
	m := f.serve(t)
	var out bytes.Buffer
	short, err := m.MP3(context.Background(), "g1", 320, 44100, &out)
	if err != nil || short != 0 {
		t.Fatalf("short %v err %v", short, err)
	}
	if !bytes.Equal(out.Bytes(), f.audio.Bytes()) || out.Len() != 173*len(frame(44100, 320)) {
		t.Errorf("got %d bytes", out.Len())
	}
	output, _ := f.started["output"].(map[string]any)
	if !f.quit || output["codec"] != "mp3" || output["bitrate"] != float64(320) {
		t.Errorf("quit %v, asked for %v", f.quit, f.started)
	}
}

// 飞牛 never makes the last piece of a song at 48 kHz: it is not waited for.
func TestNoWaitForTheLastPieceAt48k(t *testing.T) {
	f := &converter{rate: 48000, pieces: []int{84, 84, 30}, hang: map[int]bool{2: true}}
	m := f.serve(t)
	var out bytes.Buffer
	start := time.Now()
	short, err := m.MP3(context.Background(), "g1", 320, 48000, &out)
	if err != nil || time.Since(start) > 2*time.Second {
		t.Fatalf("err %v after %v", err, time.Since(start))
	}
	if want := time.Duration(30 * 0.024 * float64(time.Second)); short < want-time.Millisecond || short > want+time.Millisecond {
		t.Errorf("short %v", short)
	}
	for _, a := range f.asked {
		if a == "00002.m4s" {
			t.Error("asked for the last piece")
		}
	}
	if out.Len() != 168*len(frame(48000, 320)) {
		t.Errorf("got %d bytes", out.Len())
	}
}

// Some other song whose last piece does not come: the rest is kept, a little short.
// A smaller copy, for a slow connection: asked for at its rate, and that rate checked.
func TestTranscodedAtALowerRate(t *testing.T) {
	f := &converter{rate: 44100, pieces: []int{77, 20}}
	var out bytes.Buffer
	if _, err := f.serve(t).MP3(context.Background(), "g1", 128, 44100, &out); err != nil {
		t.Fatal(err)
	}
	output, _ := f.started["output"].(map[string]any)
	if output["bitrate"] != float64(128) || out.Len() != 97*len(frame(44100, 128)) {
		t.Errorf("asked %v, got %d bytes", f.started, out.Len())
	}
}

func TestLastPieceThatDoesNotCome(t *testing.T) {
	old := lastWait
	lastWait = 200 * time.Millisecond
	t.Cleanup(func() { lastWait = old })
	f := &converter{rate: 44100, pieces: []int{77, 40}, hang: map[int]bool{1: true}}
	short, err := f.serve(t).MP3(context.Background(), "g1", 320, 44100, &bytes.Buffer{})
	if err != nil || short < time.Second || short > 1100*time.Millisecond {
		t.Fatalf("short %v err %v", short, err)
	}
}

func TestMP3RequiresWholeLastPiece(t *testing.T) {
	tail := box("mdat", bytes.Repeat(frame(44100, 320), 40))
	n := len(tail)
	whole := fmt.Sprintf("bytes 0-%d/%d", n-1, n)
	partial := fmt.Sprintf("bytes 0-%d/%d", n-1, n+100)
	for name, tc := range map[string]struct {
		status int
		ranges []string
		wantOK bool
	}{
		"empty 416":          {http.StatusRequestedRangeNotSatisfiable, nil, false},
		"206 without range":  {http.StatusPartialContent, nil, false},
		"partial 206":        {http.StatusPartialContent, []string{partial}, false},
		"partial 200":        {http.StatusOK, []string{partial}, false},
		"conflicting ranges": {http.StatusOK, []string{whole, partial}, false},
		"whole 206":          {http.StatusPartialContent, []string{whole}, true},
	} {
		t.Run(name, func(t *testing.T) {
			f := &converter{rate: 44100, pieces: []int{77, 40}}
			f.serveHLS = func(w http.ResponseWriter, name string) bool {
				if name != "00001.m4s" {
					return false
				}
				for _, r := range tc.ranges {
					w.Header().Add("Content-Range", r)
				}
				w.WriteHeader(tc.status)
				if tc.status != http.StatusRequestedRangeNotSatisfiable {
					w.Write(tail)
				}
				return true
			}
			var out bytes.Buffer
			short, err := f.serve(t).MP3(t.Context(), "g1", 320, 44100, &out)
			if short != 0 || (err == nil) != tc.wantOK {
				t.Fatalf("short %v err %v", short, err)
			}
			if tc.wantOK && out.Len() != 117*len(frame(44100, 320)) {
				t.Fatalf("got %d bytes", out.Len())
			}
		})
	}
}

func TestBrokenConversionsAreRefused(t *testing.T) {
	const first = "#EXTINF:2.011,\n00000.m4s\n"
	repeated := listedConversion("#EXTM3U\n"+first+first+"#EXT-X-ENDLIST\n", 77)
	repeated.rate = 44100
	for name, f := range map[string]*converter{
		"a piece in the middle is missing": {rate: 44100, pieces: []int{77, 77, 20}, lost: map[int]bool{1: true}},
		"same piece listed twice":          repeated,
		"last piece cut off":               {rate: 44100, pieces: []int{77, 40}, interrupted: true},
		"shorter than the list says":       {rate: 44100, pieces: []int{77, 77, 20}, lie: 0.2},
		"not only MP3 frames":              {rate: 44100, pieces: []int{77, 77, 20}, junk: true},
		"another bit rate than asked":      {rate: 44100, pieces: []int{77, 77, 20}, kbps: 320},
	} {
		if _, err := f.serve(t).MP3(context.Background(), "g1", 128, 44100, &bytes.Buffer{}); err == nil {
			t.Errorf("%s: accepted", name)
		} else if !f.quit {
			t.Errorf("%s: not quit", name)
		}
	}
}

func listedConversion(list string, pieces ...int) *converter {
	return &converter{rate: 48000, pieces: pieces, serveHLS: func(w http.ResponseWriter, name string) bool {
		if name != "preset.m3u8" {
			return false
		}
		fmt.Fprint(w, list)
		return true
	}}
}

func checkCueRejection(t *testing.T, f *converter, rate int, ms int64, wantLength bool) {
	t.Helper()
	c, src := testCueCache(t, f, ms)
	src.Rate = rate
	cue, n, result, err := c.Verify(t.Context(), "g1", src)
	if err == nil || errors.Is(err, ErrCueLength) != wantLength || errors.Is(err, ErrCueStart) {
		t.Fatalf("want length rejection %v, got %v", wantLength, err)
	}
	files, readErr := os.ReadDir(c.MP3.Where())
	if cue != nil || n != 0 || result != (CueResult{}) || readErr != nil || len(files) != 0 {
		t.Fatal(cue, n, result, files, readErr)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if !f.quit || f.originals != 0 {
		t.Fatal(f.quit, f.originals)
	}
}

func TestCueIncompleteListCanRetry(t *testing.T) {
	const head = "#EXTM3U\n"
	const first = "#EXTINF:1.920,\n00000.m4s\n"
	const next = "#EXTINF:1.920,\n00001.m4s\n"
	const end = "#EXT-X-ENDLIST\n"
	for name, tc := range map[string]struct {
		list string
		ms   int64
	}{
		"missing first URI":  {head + "#EXTINF:1.920,\n" + next + end, 3840},
		"missing middle URI": {head + first + "#EXTINF:1.920,\n# comment\n" + next + end, 5760},
		"missing last URI":   {head + first + "#EXTINF:1.920,\n" + end, 3840},
		"within tolerance":   {head + first + "#EXTINF:0.120,\n" + end, 2040},
		"broken duration":    {head + first + "#EXTINF\n" + end, 3840},
		"missing duration":   {head + first + "00001.m4s\n" + end, 3840},
		"missing header":     {first + end, 1920},
		"joined lists":       {head + first + head + next + end, 3840},
		"missing end":        {head + first, 1920},
		"after end":          {head + first + end + next, 3840},
		"gap":                {head + first + "#EXT-X-GAP\n" + next + end, 3840},
		"byte range":         {head + "#EXTINF:1.920,\n#EXT-X-BYTERANGE:1024@0\n00000.m4s\n" + end, 3840},
		"repeated URI":       {head + first + first + end, 3840},
		"skipped":            {head + "#EXT-X-SKIP:SKIPPED-SEGMENTS=1\n" + next + end, 3840},
		"partial tail":       {head + first + "#EXT-X-PART:DURATION=0.120,URI=\"part.m4s\"\n" + end, 2040},
		"scanner error":      {head + first + end + strings.Repeat("x", 1<<17), 1920},
		"unusable URI":       {head + "#EXTINF:1.920,\n00000.m4s#part\n" + end, 3840},
	} {
		t.Run(name, func(t *testing.T) {
			f := listedConversion(tc.list, 80, 80)
			checkCueRejection(t, f, 48000, tc.ms, false)
		})
	}
}

func TestTranscodeRejectsByteRangesBeforeFetchingPieces(t *testing.T) {
	// Reading both 72 ms boxes twice would add 144 ms, within the total tolerance.
	part := box("mdat", bytes.Repeat(frame(48000, 320), 3))
	list := fmt.Sprintf("#EXTM3U\n#EXTINF:0.072,\n#EXT-X-BYTERANGE:%d@0\nshared.m4s\n"+
		"#EXTINF:0.072,\n#EXT-X-BYTERANGE:%d\nshared.m4s\n#EXT-X-ENDLIST\n", len(part), len(part))
	for _, mode := range []string{"ordinary", "verified"} {
		t.Run(mode, func(t *testing.T) {
			f := listedConversion(list)
			f.raw = bytes.Repeat(part, 2)
			if mode == "verified" {
				checkCueRejection(t, f, 48000, 144, false)
			} else {
				var out bytes.Buffer
				short, err := f.serve(t).MP3(t.Context(), "g1", 320, 48000, &out)
				if err == nil || short != 0 || out.Len() != 0 {
					t.Fatal(short, err, out.Len())
				}
			}
			f.mu.Lock()
			defer f.mu.Unlock()
			if len(f.asked) != 1 || f.asked[0] != "preset.m3u8" {
				t.Fatal(f.asked)
			}
		})
	}
}

func TestCuePieceAndTotalLengths(t *testing.T) {
	const list = "#EXTM3U\n#EXTINF:1.920,\n00000.m4s\n#EXTINF:1.920,\n00001.m4s\n#EXTINF:1.920,\n00002.m4s\n#EXT-X-ENDLIST\n"
	for name, tc := range map[string]struct {
		pieces []int
		ms     int64
		length bool
	}{
		// Each frame lasts 24 ms. The first piece is 192 ms short, the
		// next two are 96 ms long each, and the total is exactly right.
		"bad first piece":  {[]int{72, 84, 84}, 5760, false},
		"bad last piece":   {[]int{84, 84, 72}, 5760, false},
		"accumulated":      {[]int{76, 76, 80}, 5760, false},
		"list off by 251":  {[]int{79, 79, 79}, 5509, true},
		"audio off by 251": {[]int{81, 81, 81}, 5581, true},
	} {
		t.Run(name, func(t *testing.T) {
			f := listedConversion(list, tc.pieces...)
			if !tc.length {
				checkCueRejection(t, f, 48000, tc.ms, false)
				return
			}
			// Only the catalogue was off. The complete playlist and its
			// frames agree, so the measured audio must be playable.
			c, src := testCueCache(t, f, tc.ms)
			_, _, got, err := c.Verify(t.Context(), "g1", src)
			if err != nil || got.Duration != time.Duration(3*tc.pieces[0])*24*time.Millisecond {
				t.Fatal(got, err)
			}
		})
	}
}

func TestCueValidListAndToleranceEdges(t *testing.T) {
	const list = "#EXTM3U\r\n#EXT-X-MEDIA-SEQUENCE:7\r\n#EXT-X-MAP:URI=\"init.mp4\"\r\n" +
		"#EXT-X-PART:DURATION=0.120,URI=\"part.m4s\"\r\n#EXTINF:2.010,title\r\n" +
		"# comment\r\n\r\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\r\n00000.m4s\r\n#EXT-X-ENDLIST\r\n"
	// 90 frames last 2160 ms. 2.010 seconds must not truncate to 2009999999 ns.
	for _, ms := range []int64{1910, 2165, 2260} {
		f := listedConversion(list, 90)
		c, src := testCueCache(t, f, ms)
		cue, _, result, err := c.Verify(t.Context(), "g1", src)
		if err != nil || cue == nil || result.Duration != 2160*time.Millisecond || result.MissingTail != 0 {
			t.Fatal(ms, cue, result, err)
		}
	}
}

func TestCueMissingPieceLimits(t *testing.T) {
	for name, tc := range map[string]struct {
		source, output int
		pieces         []int
		lost           int
		ms             int64
	}{
		"first":       {48000, 48000, []int{80, 80, 40}, 0, 4800},
		"middle":      {48000, 48000, []int{80, 80, 40}, 1, 4800},
		"only piece":  {48000, 48000, []int{40}, 0, 960},
		"source only": {48000, 44100, []int{77, 40}, 1, 3056},
		"output only": {44100, 48000, []int{80, 40}, 1, 2880},
	} {
		t.Run(name, func(t *testing.T) {
			f := &converter{rate: tc.output, pieces: tc.pieces, lost: map[int]bool{tc.lost: true}}
			checkCueRejection(t, f, tc.source, tc.ms, false)
		})
	}

	const list = "#EXTM3U\n#EXTINF:1.920,\n00000.m4s\n#EXTINF:2.100,\n00001.m4s\n#EXT-X-ENDLIST\n"
	f := listedConversion(list, 80, 88)
	f.lost = map[int]bool{1: true}
	c, src := testCueCache(t, f, 4020)
	cue, _, result, err := c.Verify(t.Context(), "g1", src)
	if err != nil || cue == nil || cue.MissingMS != 2100 || result.Duration != 1920*time.Millisecond {
		t.Fatal(cue, result, err)
	}
	f = listedConversion(strings.Replace(list, "2.100", "2.101", 1), 80, 88)
	f.lost = map[int]bool{1: true}
	checkCueRejection(t, f, 48000, 4021, false)
}

func TestCueRequiresWholeHLSResponses(t *testing.T) {
	list := []byte("#EXTM3U\n#EXTINF:1.920,\n00000.m4s\n#EXTINF:0.960,\n00001.m4s\n#EXT-X-ENDLIST\n")
	tail := box("mdat", bytes.Repeat(frame(48000, 320), 40))
	for name, tc := range map[string]struct {
		file   string
		body   []byte
		status int
		extra  int
		ms     int64
		wantOK bool
	}{
		"partial list": {"preset.m3u8", list, http.StatusPartialContent, 100, 4800, false},
		"range error":  {"preset.m3u8", list, http.StatusRequestedRangeNotSatisfiable, 0, 2880, false},
		"tail 416":     {"00001.m4s", tail, http.StatusRequestedRangeNotSatisfiable, 0, 2880, false},
		"partial 200":  {"00001.m4s", tail, http.StatusOK, 100, 2880, false},
		"partial tail": {"00001.m4s", tail, http.StatusPartialContent, 100, 2880, false},
		"whole list":   {"preset.m3u8", list, http.StatusPartialContent, 0, 2880, true},
	} {
		t.Run(name, func(t *testing.T) {
			f := &converter{rate: 48000, pieces: []int{80, 40}}
			f.serveHLS = func(w http.ResponseWriter, name string) bool {
				if name != tc.file {
					return false
				}
				n := len(tc.body)
				w.Header().Set("Content-Range", fmt.Sprintf("bytes 0-%d/%d", n-1, n+tc.extra))
				w.WriteHeader(tc.status)
				w.Write(tc.body)
				return true
			}
			if !tc.wantOK {
				checkCueRejection(t, f, 48000, tc.ms, false)
				return
			}
			c, src := testCueCache(t, f, tc.ms)
			_, _, result, err := c.Verify(t.Context(), "g1", src)
			if err != nil || result.Duration != 2880*time.Millisecond || result.MissingTail != 0 {
				t.Fatal(result, err)
			}
		})
	}
}
