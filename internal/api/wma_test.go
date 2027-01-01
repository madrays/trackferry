package api

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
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

	"trackferry/internal/library"
	"trackferry/internal/media"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/tv"
)

// 48 kHz 的合成帧，每帧 24 ms。
func wmaTestMP3(kbps int) []byte {
	frame := make([]byte, kbps*3)
	index := map[int]byte{128: 0x94, 192: 0xb4, 320: 0xe4}
	copy(frame, []byte{0xff, 0xfb, index[kbps], 0x64})
	return bytes.Repeat(frame, 80)
}

func wmaTestServer(t *testing.T) (*Server, string, store.TrackRow, []byte) {
	t.Helper()
	s, admin, _ := setupClientTestServer(t)
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: recoveredServer{}}}
	// 原件只有 96k，所有兼容档都比它大。GUID 的后缀不能用作下载后缀。
	original := bytes.Repeat([]byte{0x30, 0x26, 0xb2, 0x75, 0x8e, 0x66, 0xcf, 0x11}, 2880)
	row := store.TrackRow{GUID: "demo.asf", Path: "fn:demo.asf", FilePath: "浅湾.asf", Title: "浅湾", Format: "wma",
		Size: int64(len(original)), DurationMS: 1920, SampleRate: 48000, Bits: 24}
	if err := s.Store.SaveTracks(t.Context(), 2, []store.TrackRow{row}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	song, ok := s.Library.ByPath(row.Path)
	if !ok || song.Cue != nil {
		t.Fatal("missing original")
	}
	s.Stream.Media = s.Library.Media
	s.Stream.RemotePrefixes = []string{library.RemotePrefix}
	s.Stream.Remote = func(rel string) (stream.Opener, string) {
		if rel != row.Path {
			t.Errorf("unexpected track %q", rel)
		}
		return func(ctx context.Context, rng string) (*http.Response, error) {
			req := httptest.NewRequestWithContext(ctx, "GET", "/original.wma", nil)
			req.Header.Set("Range", rng)
			rec := httptest.NewRecorder()
			rec.Header().Set("Content-Type", "application/octet-stream")
			http.ServeContent(rec, req, "original.wma", time.Time{}, bytes.NewReader(original))
			return rec.Result(), nil
		}, ".wma"
	}
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 1<<20)
	s.Stream.Transcode = func(_ context.Context, _ string, kbps int, w io.Writer) error {
		_, err := w.Write(wmaTestMP3(kbps))
		return err
	}
	return s, admin, song, original
}

func folderWMATestServer(t *testing.T) (*Server, string, store.TrackRow, []byte) {
	t.Helper()
	s, admin, root := setupClientTestServer(t)
	original := bytes.Repeat([]byte("original"), 2880)
	row := store.TrackRow{Path: "虚构专辑/浅湾.WMA", Title: "浅湾", Format: "wma",
		Size: int64(len(original)), DurationMS: 1920, SampleRate: 48000, Bits: 24}
	path := filepath.Join(root, row.Path)
	if err := os.WriteFile(path, original, 0o600); err != nil {
		t.Fatal(err)
	}
	fi, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	row.MTimeMS = fi.ModTime().UnixMilli()
	if err := s.Store.SaveTracks(t.Context(), 2, []store.TrackRow{row}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	song, ok := s.Library.ByPath(row.Path)
	if !ok || song.Cue != nil || song.Remote() {
		t.Fatal("missing file")
	}
	dir := t.TempDir()
	for _, rate := range []int{128, 192, 320} {
		if err := os.WriteFile(filepath.Join(dir, strconv.Itoa(rate)+"k"), wmaTestMP3(rate), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	encoder := filepath.Join(dir, "ffmpeg")
	const script = `#!/bin/sh
set -eu
for arg in "$@"; do
  case "$arg" in 128k|192k|320k) rate="$arg";; esac
done
cat "$(dirname "$0")/$rate" > "$arg"
`
	if err := os.WriteFile(encoder, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	s.Stream.Media = s.Library.Media
	s.Stream.MP3 = stream.NewMP3(encoder, t.TempDir(), 1<<20)
	return s, admin, song, original
}

type wmaFixture func(*testing.T) (*Server, string, store.TrackRow, []byte)

func TestFeiniuWMAPlayback(t *testing.T) { testWMAPlayback(t, wmaTestServer, "feiniu") }
func TestFolderWMAPlayback(t *testing.T) { testWMAPlayback(t, folderWMATestServer, "folder") }

func testWMAPlayback(t *testing.T, setup wmaFixture, origin string) {
	s, admin, song, original := setup(t)
	screen := strings.Repeat("5a", 32)
	s.TV = tv.NewPairer(strings.Repeat("ab", 32), "演示", s.Store)
	sum := sha256.Sum256([]byte(screen))
	if _, err := s.Store.AddTV(t.Context(), "screen", "演示", time.Now().UTC().Format(time.RFC3339), sum[:]); err != nil {
		t.Fatal(err)
	}
	h, television := s.Handler(), s.TVHandler()
	client := issueTestClientToken(t, h)
	id := strconv.FormatInt(song.ID, 10)
	web, audio := "/api/here/audio?track="+id, tvAPI+"/audio?track="+id
	play, save := clientAPI+"/stream/"+id, clientAPI+"/download/track:"+id
	tech := func(query string) techView {
		t.Helper()
		r := clientCall(television, "GET", tvAPI+"/tech?track="+id+query, screen, "", nil, "")
		var v techView
		if r.Code != 200 || json.Unmarshal(r.Body.Bytes(), &v) != nil || v.Origin != origin || v.Cue || v.DTS || v.STRM {
			t.Fatal(query, r.Code, r.Body)
		}
		return v
	}
	if v := tech("&wma=mp3"); v.Format != "wma" || v.From != "" {
		t.Fatal("unmade copy", v)
	}
	tags := map[int]string{}
	for _, tc := range []struct {
		handler    http.Handler
		auth, path string
		kbps       int
	}{
		{h, client, save, 0},
		{h, client, save + "?quality=original", 0},
		{h, admin, web + "&wma=original&index=1", 0},
		{television, screen, audio + "&wma=original", 0},
		{h, client, play + "?quality=original&wma=original", 0},
		{h, admin, web, 320},
		{h, admin, web + "&wma=unknown", 320},
		{television, screen, audio + "&quality=original", 320},
		{h, client, play + "?quality=original", 320},
		{h, client, save + "?quality=original&wma=mp3", 320},
		{h, admin, web + "&wma=mp3&kbps=192&codec=aac", 320},
		{h, admin, web + "&wma=original&kbps=128", 320},
		{television, screen, audio + "&wma=mp3&quality=192", 320},
		{television, screen, audio + "&wma=original&quality=192", 320},
		{h, client, play + "?wma=mp3&quality=128", 320},
		{h, client, play + "?wma=original&quality=128", 320},
		{h, client, play + "?quality=128", 320},
		{h, client, save + "?quality=192", 192},
		{h, client, save + "?quality=192&wma=original", 192},
		{h, client, save + "?wma=mp3&quality=128&codec=aac", 128},
	} {
		if r := clientCall(tc.handler, "GET", tc.path, "", "", nil, ""); r.Code != 401 {
			t.Fatalf("guest: %s: %d", tc.path, r.Code)
		}
		get := func(method string, headers map[string]string) *httptest.ResponseRecorder {
			return clientCall(tc.handler, method, tc.path, tc.auth, "", headers, "")
		}
		want, contentType, ext := original, "audio/x-ms-wma", ".wma"
		if tc.kbps > 0 {
			want, contentType, ext = wmaTestMP3(tc.kbps), "audio/mpeg", ".mp3"
		}
		r := get("GET", nil)
		tag := r.Header().Get("ETag")
		if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), want) || tag == "" || r.Header().Get("Content-Type") != contentType ||
			r.Header().Get("Cache-Control") != "no-store" || r.Header().Get("Accept-Ranges") != "bytes" {
			t.Fatal(tc.path, r.Code, r.Header(), r.Body.Len())
		}
		cd := r.Header().Get("Content-Disposition")
		if strings.HasPrefix(tc.path, save) {
			if !strings.HasPrefix(cd, "attachment;") || !strings.HasSuffix(cd, ext) {
				t.Fatal(tc.path, cd)
			}
		} else if cd != "" {
			t.Fatal(tc.path, cd)
		}
		for rate, other := range tags {
			if (tc.kbps == rate) != (tag == other) {
				t.Fatal("variant ETag", tc.path, tag, tags)
			}
		}
		tags[tc.kbps] = tag
		if head := get("HEAD", nil); head.Code != 200 || head.Body.Len() != 0 || head.Header().Get("Content-Length") != strconv.Itoa(len(want)) || head.Header().Get("ETag") != tag {
			t.Fatal(tc.path, head.Code, head.Header())
		}
		part := get("GET", map[string]string{"Range": "bytes=13-57", "If-Range": tag})
		if part.Code != 206 || !bytes.Equal(part.Body.Bytes(), want[13:58]) || part.Header().Get("Content-Type") != contentType ||
			part.Header().Get("Content-Range") != fmt.Sprintf("bytes 13-57/%d", len(want)) || part.Header().Get("ETag") != tag {
			t.Fatal(tc.path, part.Code, part.Header(), part.Body.Len())
		}
		if cached := get("GET", map[string]string{"If-None-Match": tag}); cached.Code != 304 || cached.Body.Len() != 0 {
			t.Fatal(tc.path, cached.Code)
		}
	}
	for path, size := range map[string]int{save: len(original), play: len(wmaTestMP3(320))} {
		r := clientCall(h, "GET", path, client, "", map[string]string{"Range": "bytes=999999-"}, "")
		if r.Code != 416 || r.Header().Get("Content-Range") != fmt.Sprintf("bytes */%d", size) || r.Header().Get("Content-Disposition") != "" {
			t.Fatal(path, r.Code, r.Header())
		}
	}
	for path, old := range map[string]string{save: tags[320], play: tags[0], save + "?quality=128": tags[192]} {
		r := clientCall(h, "GET", path, client, "", map[string]string{"Range": "bytes=100-", "If-Range": old, "If-None-Match": old}, "")
		if r.Code != 200 || r.Header().Get("Content-Range") != "" || r.Header().Get("ETag") == old {
			t.Fatal(path, r.Code, r.Header())
		}
	}
	if meta := s.clientTrackFrom(song); meta.Format != "wma" || meta.Size != song.Size || strconv.Quote(meta.MediaVersion) != tags[0] {
		t.Fatal(meta)
	}
	for _, query := range []string{"", "&wma=original"} {
		if v := tech(query); v.Format != "wma" || v.Kbps != 96 || v.Bits != 24 || v.SampleRate != 48000 || v.Tier != "standard" || v.From != "" {
			t.Fatal(query, v)
		}
	}
	for _, query := range []string{"&wma=mp3", "&quality=192&wma=mp3", "&kbps=128&codec=aac"} {
		if v := tech(query); v.Format != "mp3" || v.Kbps != 320 || !strings.HasPrefix(v.From, "WMA") || !v.Known {
			t.Fatal(query, v)
		}
	}
}

func TestFeiniuWMAPreload(t *testing.T) { testWMAPreload(t, wmaTestServer) }
func TestFolderWMAPreload(t *testing.T) { testWMAPreload(t, folderWMATestServer) }

func testWMAPreload(t *testing.T, setup wmaFixture) {
	s, _, song, original := setup(t)
	ctx := t.Context()
	cred, err := clientAdminCredential()
	if err != nil {
		t.Fatal(err)
	}
	member, err := s.Store.CreateMemberWithPolicy(ctx, "listener", "听众", cred, store.LocalOnly)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Store.CreateSessionForUser(ctx, member.ID, "test-listen", time.Now().Add(time.Hour), "网页"); err != nil {
		t.Fatal(err)
	}
	server, err := s.Store.ServerID(ctx)
	if err != nil {
		t.Fatal(err)
	}
	owner := server + ":" + strconv.FormatInt(member.ID, 10)
	h := s.Handler()
	path := "/api/here/audio?track=" + strconv.FormatInt(song.ID, 10)
	get := func(mode, scope string) *httptest.ResponseRecorder {
		headers := map[string]string{"Cookie": sessionCookie + "=test-listen", "Range": "bytes=0-127"}
		if scope != "" {
			headers["X-TrackFerry-Preload"] = scope
		}
		return clientCall(h, "GET", path+"&wma="+mode, "", "", headers, "")
	}
	var conversions atomic.Int32
	if song.Remote() {
		transcode := s.Stream.Transcode
		s.Stream.Transcode = func(ctx context.Context, rel string, kbps int, w io.Writer) error {
			conversions.Add(1)
			return transcode(ctx, rel, kbps, w)
		}
	} else {
		s.Stream.MP3.Grew = func() { conversions.Add(1) }
	}
	for _, mode := range []string{"original", "mp3"} {
		if wrong := get(mode, "other:"+owner); wrong.Code != 204 || wrong.Body.Len() != 0 || wrong.Header().Get("X-TrackFerry-Preload") != "" {
			t.Fatal("different owner", wrong.Code, wrong.Header())
		}
	}
	if conversions.Load() != 0 {
		t.Fatal("transcoded before checking owner")
	}
	for _, mode := range []string{"original", "mp3", "original"} {
		want := original
		if mode == "mp3" {
			want = wmaTestMP3(320)
		}
		pre, play := get(mode, owner), get(mode, "")
		if pre.Code != 206 || pre.Header().Get("X-TrackFerry-Preload") != "1" || !bytes.Equal(pre.Body.Bytes(), want[:128]) ||
			play.Code != 206 || play.Header().Get("X-TrackFerry-Preload") != "" || !bytes.Equal(play.Body.Bytes(), want[:128]) ||
			pre.Header().Get("ETag") != play.Header().Get("ETag") {
			t.Fatal(mode, pre.Code, pre.Header(), play.Code, play.Header())
		}
	}
	if conversions.Load() != 1 {
		t.Fatal("conversions", conversions.Load())
	}
}

func TestWMAResumeAfterRebuild(t *testing.T) {
	for name, setup := range map[string]wmaFixture{"remote": wmaTestServer, "folder": folderWMATestServer} {
		t.Run(name, func(t *testing.T) {
			s, _, song, _ := setup(t)
			h := s.Handler()
			client := issueTestClientToken(t, h)
			id := strconv.FormatInt(song.ID, 10)
			play, save := clientAPI+"/stream/"+id, clientAPI+"/download/"+id+"?wma=mp3"
			request := func(method, path string, headers map[string]string) *httptest.ResponseRecorder {
				return clientCall(h, method, path, client, "", headers, "")
			}
			var copies atomic.Int32
			s.Stream.MP3.Grew = func() { copies.Add(1) }
			rebuild := func(data []byte) {
				t.Helper()
				if err := os.RemoveAll(s.Stream.MP3.Where()); err != nil {
					t.Fatal(err)
				}
				if song.Remote() {
					s.Stream.Transcode = func(_ context.Context, _ string, _ int, w io.Writer) error {
						_, err := w.Write(data)
						return err
					}
				} else if err := os.WriteFile(filepath.Join(filepath.Dir(s.Stream.MP3.FFmpeg), "320k"), data, 0o600); err != nil {
					t.Fatal(err)
				}
			}

			first := wmaTestMP3(320)
			prefix := request("GET", save, map[string]string{"Range": "bytes=0-4095"})
			old := prefix.Header().Get("ETag")
			if prefix.Code != 206 || !bytes.Equal(prefix.Body.Bytes(), first[:4096]) || old == "" || strings.HasPrefix(old, "W/") {
				t.Fatal(prefix.Code, prefix.Header(), prefix.Body.Len())
			}
			// 原件和码率未变，新成品甚至等长，但旧断点前的音频已不同。
			next := bytes.Clone(first)
			next[3137]++
			rebuild(next)
			full := request("GET", save, map[string]string{"Range": "bytes=4096-", "If-Range": old, "If-None-Match": old})
			tag := full.Header().Get("ETag")
			if full.Code != 200 || full.Header().Get("Content-Range") != "" || !bytes.Equal(full.Body.Bytes(), next) ||
				tag == old || tag == "" || strings.HasPrefix(tag, "W/") {
				t.Fatal(full.Code, full.Header(), full.Body.Len())
			}
			head := request("HEAD", play, map[string]string{"If-None-Match": old})
			if head.Code != 200 || head.Body.Len() != 0 || head.Header().Get("ETag") != tag || head.Header().Get("Content-Length") != strconv.Itoa(len(next)) {
				t.Fatal(head.Code, head.Header())
			}
			for _, method := range []string{"HEAD", "GET"} {
				hit := request(method, play, map[string]string{"If-None-Match": "W/" + tag})
				if hit.Code != 304 || hit.Body.Len() != 0 || hit.Header().Get("ETag") != tag {
					t.Fatal(method, hit.Code, hit.Header())
				}
			}
			for _, stale := range []string{trackETag(song, "320", "mp3"), "W/" + tag} {
				r := request("GET", save, map[string]string{"Range": "bytes=4096-", "If-Range": stale})
				if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), next) || r.Header().Get("ETag") != tag {
					t.Fatal(r.Code, r.Header(), r.Body.Len())
				}
			}
			part := request("GET", save, map[string]string{"Range": "bytes=4096-", "If-Range": tag})
			if part.Code != 206 || !bytes.Equal(part.Body.Bytes(), next[4096:]) || part.Header().Get("ETag") != tag || copies.Load() != 2 {
				t.Fatal(part.Code, part.Header(), part.Body.Len(), copies.Load())
			}

			rebuild(next[:len(next)-1])
			failed := request("GET", save, map[string]string{"If-None-Match": tag})
			if failed.Code != 502 || failed.Header().Get("ETag") != "" || failed.Header().Get("Content-Disposition") != "" ||
				s.Stream.HasAt(song.Path, 320, false) || copies.Load() != 2 {
				t.Fatal(failed.Code, failed.Header(), copies.Load())
			}
			rebuild(next)
			retry := request("HEAD", save, map[string]string{"If-None-Match": tag})
			if retry.Code != 304 || retry.Body.Len() != 0 || retry.Header().Get("ETag") != tag || copies.Load() != 3 {
				t.Fatal(retry.Code, retry.Header(), copies.Load())
			}
		})
	}
}

func TestFeiniuWMATranscodeFailure(t *testing.T) {
	s, admin, song, original := wmaTestServer(t)
	h := s.Handler()
	client := issueTestClientToken(t, h)
	id := strconv.FormatInt(song.ID, 10)
	var opens atomic.Int32
	s.Stream.Remote = func(string) (stream.Opener, string) {
		return func(context.Context, string) (*http.Response, error) {
			opens.Add(1)
			return nil, errors.New("unexpected original")
		}, ".wma"
	}
	s.Stream.Transcode = func(_ context.Context, _ string, kbps int, w io.Writer) error {
		if kbps == 128 {
			w.Write(wmaTestMP3(kbps))
			return io.ErrUnexpectedEOF
		}
		// 上游误把原文件当作成功的转码结果。
		_, err := w.Write(original)
		return err
	}
	for _, tc := range []struct{ path, auth string }{
		{"/api/here/audio?track=" + id, admin},
		{clientAPI + "/stream/" + id + "?wma=mp3", client},
		{clientAPI + "/download/" + id + "?wma=mp3", client},
		{clientAPI + "/download/" + id + "?quality=128", client},
	} {
		r := clientCall(h, "GET", tc.path, tc.auth, "", map[string]string{"Range": "bytes=0-127"}, "")
		if r.Code != 502 || r.Header().Get("ETag") != "" || r.Header().Get("Content-Disposition") != "" ||
			!strings.HasPrefix(r.Header().Get("Content-Type"), "application/json") || bytes.Contains(r.Body.Bytes(), original[:8]) {
			t.Fatal(tc.path, r.Code, r.Header(), r.Body.Len())
		}
	}
	if opens.Load() != 0 || s.Stream.HasAt(song.Path, 320, false) || s.Stream.HasAt(song.Path, 128, false) {
		t.Fatal("retried original or cached invalid data")
	}
}

func TestFolderWMAWithLeadingID3(t *testing.T) {
	ff := stream.FindFFmpeg("")
	if ff == "" {
		t.Skip("integration test requires ffmpeg")
	}
	s, admin, root := setupClientTestServer(t)
	const name = "tone.wma"
	path := filepath.Join(root, name)
	cmd := exec.CommandContext(t.Context(), ff, "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=528:duration=4",
		"-c:a", "wmav2", "-b:a", "128k", "-metadata", "title=单音", "-metadata", "artist=测试", path)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	asf, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	original := append([]byte("ID3\x03\x00\x00\x00\x00\x00\x0cTIT2\x00\x00\x00\x02\x00\x00\x00X"), asf...)
	if err := os.WriteFile(path, original, 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	row, ok := s.Library.ByPath(name)
	if !ok || row.Title != "单音" || row.Artist != "测试" || row.DurationMS < 3900 || row.DurationMS > 4100 ||
		row.Format != "wma" || row.Size != int64(len(original)) || s.trackTech(row).Kbps != 128 {
		t.Fatalf("scan: %+v, %+v", row, s.Library.Status().Last)
	}
	s.Stream.MP3 = stream.NewMP3(ff, t.TempDir(), 1<<20)
	h := s.Handler()
	url := "/api/here/audio?track=" + strconv.FormatInt(row.ID, 10) + "&wma="
	raw := clientCall(h, "GET", url+"original", admin, "", nil, "")
	if raw.Code != 200 || !bytes.Equal(raw.Body.Bytes(), original) {
		t.Fatal("original", raw.Code, raw.Body.Len())
	}
	play := clientCall(h, "GET", url+"mp3", admin, "", nil, "")
	if play.Code != 200 || play.Header().Get("Content-Type") != "audio/mpeg" {
		t.Fatal("copy", play.Code, play.Body)
	}
	decode := exec.CommandContext(t.Context(), ff, "-loglevel", "error", "-i", "pipe:0", "-ac", "1", "-ar", "44100", "-f", "s16le", "pipe:1")
	decode.Stdin = play.Body
	pcm, err := decode.Output()
	if err != nil || len(pcm) < 3.8*44100*2 || bytes.Count(pcm, []byte{0}) == len(pcm) {
		t.Fatal("decoded copy", err, len(pcm))
	}
}

func TestFolderWMAWithoutConverter(t *testing.T) {
	s, admin, song, original := folderWMATestServer(t)
	s.Stream.MP3.FFmpeg = ""
	h := s.Handler()
	client := issueTestClientToken(t, h)
	id := strconv.FormatInt(song.ID, 10)
	web, save := "/api/here/audio?track="+id, clientAPI+"/download/"+id
	for _, tc := range []struct{ path, auth string }{
		{web, admin},
		{web + "&wma=mp3", admin},
		{clientAPI + "/stream/" + id + "?quality=original", client},
		{save + "?quality=128", client},
	} {
		r := clientCall(h, "GET", tc.path, tc.auth, "", nil, "")
		if r.Code != 502 || r.Header().Get("ETag") != "" || r.Header().Get("Content-Disposition") != "" ||
			!strings.HasPrefix(r.Header().Get("Content-Type"), "application/json") || bytes.Contains(r.Body.Bytes(), original[:8]) {
			t.Fatal(tc.path, r.Code, r.Header(), r.Body.Len())
		}
	}
	for _, tc := range []struct{ path, auth string }{{web + "&wma=original", admin}, {save, client}} {
		r := clientCall(h, "GET", tc.path, tc.auth, "", nil, "")
		if r.Code != 200 || r.Header().Get("Content-Type") != "audio/x-ms-wma" || !bytes.Equal(r.Body.Bytes(), original) {
			t.Fatal(tc.path, r.Code, r.Header(), r.Body.Len())
		}
	}
}

func TestFolderWMAReplacedBeforeScan(t *testing.T) {
	s, admin, song, original := folderWMATestServer(t)
	h := s.Handler()
	path := "/api/here/audio?track=" + strconv.FormatInt(song.ID, 10) + "&wma="
	tags := map[string]string{}
	for _, mode := range []string{"original", "mp3"} {
		r := clientCall(h, "GET", path+mode, admin, "", nil, "")
		if r.Code != 200 || r.Header().Get("ETag") == "" {
			t.Fatal(r.Code, r.Header())
		}
		tags[mode] = r.Header().Get("ETag")
	}
	replacement := bytes.Repeat([]byte("replaced"), len(original)/8)
	file := s.Library.File(song.Path)
	if err := os.WriteFile(file, replacement, 0o600); err != nil {
		t.Fatal(err)
	}
	when := time.UnixMilli(song.MTimeMS).Add(time.Minute)
	if err := os.Chtimes(file, when, when); err != nil {
		t.Fatal(err)
	}
	if s.Stream.HasAt(song.Path, 320, false) {
		t.Fatal("replacement reused old MP3")
	}
	for mode, tag := range tags {
		headers := map[string]string{"If-Range": tag, "If-None-Match": tag, "Range": "bytes=32-"}
		r := clientCall(h, "GET", path+mode, admin, "", headers, "")
		if r.Code != 200 || r.Header().Get("ETag") == tag || r.Header().Get("ETag") == "" ||
			mode == "original" && !bytes.Equal(r.Body.Bytes(), replacement) {
			t.Fatal(mode, r.Code, r.Header())
		}
	}
}

func TestWMAExcludesPointersAndVirtualTracks(t *testing.T) {
	for _, row := range []store.TrackRow{
		{Format: "wma", Path: "song.wma.strm"},
		{Format: "wma", Path: "nd:song.wma", GUID: "song.wma"},
		{Format: "wma", Path: "fn:file:song.wma", StreamGUID: "song"},
		{Format: "wma", Path: "disc.wma", Cue: &media.Cue{}},
		{Format: "wma", Path: "fn:disc", GUID: "disc", Cue: &media.Cue{Source: media.CueSource{DTS: true}}},
	} {
		if plainWMA(row) {
			t.Fatal("selected WMA original", row.Path)
		}
	}
	s, admin, root := setupClientTestServer(t)
	row := store.TrackRow{Format: "wma", Path: "虚构专辑/指向.wma.STRM", Title: "指向"}
	if err := os.WriteFile(filepath.Join(root, row.Path), []byte("song1.wav"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SaveTracks(t.Context(), 2, []store.TrackRow{row}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	song, ok := s.Library.ByPath(row.Path)
	if !ok {
		t.Fatal("missing pointer")
	}
	if v := s.trackTech(song); !v.STRM || v.Known {
		t.Fatal("version offered a pointer as a verified file", v)
	}
	id := strconv.FormatInt(song.ID, 10)
	h := s.Handler()
	r := httptest.NewRecorder()
	s.tech(r, httptest.NewRequest("GET", "/api/tech?track="+id, nil))
	var v techView
	if r.Code != 200 || json.Unmarshal(r.Body.Bytes(), &v) != nil || !v.STRM {
		t.Fatal(r.Code, r.Body)
	}
	target := clientCall(h, "GET", "/api/here/audio?track=1", admin, "", nil, "")
	for _, mode := range []string{"original", "mp3"} {
		r := clientCall(h, "GET", "/api/here/audio?track="+id+"&wma="+mode, admin, "", nil, "")
		if target.Code != 200 || r.Code != 200 || !bytes.Equal(r.Body.Bytes(), target.Body.Bytes()) ||
			r.Header().Get("Content-Type") != target.Header().Get("Content-Type") {
			t.Fatal(mode, r.Code, r.Header())
		}
	}
}

func TestWMAOptionLeavesOtherTracksAlone(t *testing.T) {
	s, admin, _ := setupClientTestServer(t)
	h := s.Handler()
	path := "/api/here/audio?track=1"
	plain := clientCall(h, "GET", path, admin, "", nil, "")
	for _, mode := range []string{"original", "mp3"} {
		r := clientCall(h, "GET", path+"&wma="+mode, admin, "", nil, "")
		if r.Code != 200 || !bytes.Equal(r.Body.Bytes(), plain.Body.Bytes()) || r.Header().Get("Content-Type") != plain.Header().Get("Content-Type") {
			t.Fatal(mode, r.Code, r.Header())
		}
	}
}
