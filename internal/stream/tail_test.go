package stream

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

// 播放器收到的数据比声明的短时，会从断点再要一次。416 给出的总长正好等于请求的起点，
// Media3、浏览器和桌面端都当作播完。
func TestSongEndsWhereItsSourceHasNoMore(t *testing.T) {
	quick(t)
	data := bytes.Repeat(song(), 3) // 9 MB，约等于 4 分钟的 320k
	size := len(data)
	const near = 240 << 10 // 320k 下约 6 秒
	bare := func(w http.ResponseWriter, _ int) { w.WriteHeader(http.StatusRequestedRangeNotSatisfiable) }
	total := func(n int) func(http.ResponseWriter, int) {
		return func(w http.ResponseWriter, _ int) {
			w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", n))
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
		}
	}
	empty := func(w http.ResponseWriter, _ int) { w.Header().Set("Content-Length", "0") }
	// again 从头再发一遍（不理会 Range），发到 n 为止。
	again := func(n int) func(http.ResponseWriter, int) {
		return func(w http.ResponseWriter, _ int) {
			w.Header().Set("Content-Length", fmt.Sprint(size))
			w.Write(data[:n])
		}
	}
	rest := func(w http.ResponseWriter, from int) {
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", from, size-1, size))
		w.Header().Set("Content-Length", fmt.Sprint(size-from))
		w.WriteHeader(http.StatusPartialContent)
		w.Write(data[from:])
	}
	gone := func(http.ResponseWriter, int) { panic(http.ErrAbortHandler) }

	const (
		whole = iota // 一次读完整首
		ended        // 播放器再要一次后，得知已经播完
		cut          // 仍是断线，播放器照常重试或报错
	)
	for _, tc := range []struct {
		name   string
		short  int  // 比声明的少多少
		hang   bool // 不断开，只是不再发
		resume func(w http.ResponseWriter, from int)
		want   int
	}{
		{"complete", 0, false, bare, whole},
		{"resumed near the end", near, false, rest, whole},
		{"resumed after a stall near the end", near, true, rest, whole},
		{"resumed in the middle", size / 2, false, rest, whole},

		{"416", near, false, bare, ended},
		{"416 after a stall", near, true, bare, ended},
		{"416 with the real size", near, false, total(size - near), ended},
		{"empty answer", near, false, empty, ended},
		{"range ignored", near, false, again(size - near), ended},
		{"range ignored after a stall", near, true, again(size - near), ended},

		{"middle, 416", size / 2, false, bare, cut},
		{"middle, range ignored", size / 2, false, again(size / 2), cut},
		{"just before the tail", size/20 + 1, false, bare, cut},
		{"416 with another size", near, false, total(size), cut},
		{"second time broke earlier", near, false, again(size - 2*near), cut},
		{"source gone", near, false, gone, cut},
	} {
		t.Run(tc.name, func(t *testing.T) {
			stop := size - tc.short
			up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "audio/mpeg")
				var from int
				if fmt.Sscanf(r.Header.Get("Range"), "bytes=%d-", &from); from > 0 {
					tc.resume(w, from)
					return
				}
				w.Header().Set("Content-Length", fmt.Sprint(size))
				w.Write(data[:stop])
				if tc.hang {
					w.(http.Flusher).Flush()
					<-r.Context().Done()
				}
			}))
			defer up.Close()
			open := func(ctx context.Context, rng string) (*http.Response, error) {
				req, _ := http.NewRequestWithContext(ctx, "GET", up.URL, nil)
				if rng != "" {
					req.Header.Set("Range", rng)
				}
				return up.Client().Do(req)
			}
			s := New("", t.TempDir())
			s.RemotePrefixes = []string{"srv/"}
			s.Remote = func(string) (Opener, string) { return open, ".mp3" }
			front := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/download" {
					w.Header().Set("Content-Disposition", "attachment")
				}
				if r.URL.Path == "/online" {
					s.ProxyHere(w, r, open, "k", "x")
				} else if err := s.SongHere(w, r, "srv/a.mp3", "x", false); err != nil {
					t.Error(err)
				}
			}))
			defer front.Close()
			get := func(path string, from int) (*http.Response, []byte, error) {
				req, _ := http.NewRequest("GET", front.URL+path, nil)
				if from > 0 {
					req.Header.Set("Range", fmt.Sprintf("bytes=%d-", from))
				}
				resp, err := front.Client().Do(req)
				if err != nil {
					t.Fatal(err)
				}
				defer resp.Body.Close()
				b, err := io.ReadAll(resp.Body)
				return resp, b, err
			}
			// over 是播放器从断点再要一次后，会不会当作播完。
			over := func(path string) bool {
				resp, _, _ := get(path, stop)
				return resp.StatusCode == http.StatusRequestedRangeNotSatisfiable &&
					resp.Header.Get("Content-Range") == fmt.Sprintf("bytes */%d", stop)
			}
			for _, path := range []string{"/online", "/library"} {
				_, got, err := get(path, 0)
				if tc.want == whole {
					if err != nil || !bytes.Equal(got, data) {
						t.Fatalf("%s: %d of %d bytes, %v", path, len(got), size, err)
					}
					continue
				}
				if err == nil || !bytes.Equal(got, data[:stop]) {
					t.Fatalf("%s: a short song must break off: %d bytes, %v", path, len(got), err)
				}
				if got := over(path); got != (tc.want == ended) {
					t.Fatalf("%s: taken as over: %v", path, got)
				}
			}
			// 下载不能把短了的文件当成完整的。来源自己说明实际总长的除外。
			if tc.want == ended && tc.name != "416 with the real size" {
				if _, _, err := get("/download", 0); err == nil {
					t.Fatal("a short download must fail")
				}
				if over("/download") {
					t.Fatal("a short download was taken as complete")
				}
			}
		})
	}
}

// 第二次给出了更多数据：全部转给播放器，不能停在上次断开的地方。
func TestReplayGivesWhatWasMissing(t *testing.T) {
	quick(t)
	data := song()
	stop, asked := len(data)-(100<<10), 0
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", fmt.Sprint(len(data)))
		if asked++; asked < 3 { // 第一次，和代理当场的续传
			w.Write(data[:stop])
			return
		}
		w.Write(data)
	}))
	defer up.Close()
	s := New("", t.TempDir())
	front := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.ProxyHere(w, r, func(ctx context.Context, rng string) (*http.Response, error) {
			req, _ := http.NewRequestWithContext(ctx, "GET", up.URL, nil)
			req.Header.Set("Range", rng)
			return up.Client().Do(req)
		}, "k", "x")
	}))
	defer front.Close()
	for _, rng := range []string{"", fmt.Sprintf("bytes=%d-", stop)} {
		req, _ := http.NewRequest("GET", front.URL, nil)
		if rng != "" {
			req.Header.Set("Range", rng)
		}
		resp, err := front.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		got, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if rng != "" && (err != nil || resp.StatusCode != http.StatusPartialContent || !bytes.Equal(got, data[stop:])) {
			t.Fatalf("%d, %d bytes, %v", resp.StatusCode, len(got), err)
		}
	}
}
