package stream

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"testing/synctest"
	"time"
)

func TestProbeBeforeDownloadAndAfterExpiry(t *testing.T) {
	s := New("http://nas", t.TempDir())
	h, err := s.Tone()
	if err != nil {
		t.Fatal(err)
	}
	var p Playback
	h.Bind(&p, 1)
	fetch := func(method, rng string, code int) {
		t.Helper()
		w := httptest.NewRecorder()
		r := httptest.NewRequest(method, h.URL, nil)
		r.Header.Set("Range", rng)
		s.ServeHTTP(w, r)
		if w.Code != code || code == 410 && w.Body.Len() != 0 {
			t.Fatal(w.Code, w.Body.Len())
		}
	}
	fetch("HEAD", "", 200)
	select {
	case <-h.Fetched():
	default:
		t.Fatal("missing initial fetch")
	}
	if !h.Lost() || h.Served().Bytes != 0 {
		t.Errorf("initial HEAD: %+v", h.Served())
	}
	fetch("GET", "bytes=0-0", 206)
	if !h.Lost() || h.Served().Bytes != 1 {
		t.Errorf("initial byte: %+v", h.Served())
	}
	fetch("GET", "bytes=0-99", 206)
	before := h.Served()
	fetch("HEAD", "", 200)
	fetch("GET", "bytes=5-5", 206)
	if _, n := h.First(); n != 5 || !h.Lost() || before.Bytes != 100 || h.Served() != before {
		t.Errorf("requests %d, before %+v after %+v", n, before, h.Served())
	}
	// Resuming at the final byte still completes the transfer.
	fetch("GET", "bytes="+strconv.FormatInt(before.Total-1, 10)+"-", 206)
	if h.Lost() || h.Served().Bytes != before.Total {
		t.Fatal("last byte not counted", h.Served())
	}
	p.ExpirePending(1)
	fetch("HEAD", "", 410)
	fetch("GET", "bytes=0-0", 410)
}

func TestByteProbeIgnoredBySource(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := New("http://nas", t.TempDir())
		data := bytes.Repeat([]byte("a"), 4096)
		knownLength := true
		h, err := s.Proxy(func(_ context.Context, rng string) (*http.Response, error) {
			n, code := len(data), 200
			header := http.Header{}
			if rng == "bytes=0-99" {
				n, code = 100, 206
				header.Set("Content-Range", "bytes 0-99/4096")
			}
			if knownLength {
				header.Set("Content-Length", strconv.Itoa(n))
			} else {
				return &http.Response{StatusCode: code, Header: header, Body: io.NopCloser(bytes.NewReader(data))}, nil
			}
			return &http.Response{StatusCode: code, Header: header, ContentLength: int64(n), Body: io.NopCloser(bytes.NewReader(data[:n]))}, nil
		}, "song", time.Minute)
		if err != nil {
			t.Fatal(err)
		}
		get := func(rng string) *httptest.ResponseRecorder {
			w := httptest.NewRecorder()
			r := httptest.NewRequest("GET", h.URL, nil)
			r.Header.Set("Range", rng)
			s.ServeHTTP(w, r)
			return w
		}
		if get("bytes=0-99").Code != 206 || !h.Lost() {
			t.Fatal("expected incomplete first request")
		}
		time.Sleep(time.Minute)
		h.HoldReplays()
		ready := make(chan *httptest.ResponseRecorder, 1)
		go func() { ready <- get("bytes=0-0") }()
		select {
		case <-h.Restarted():
		case <-time.After(time.Second):
			t.Fatal("missed full replay")
		}
		synctest.Wait()
		if len(ready) != 0 {
			t.Fatal("full replay was not held")
		}
		h.Release()
		w := <-ready
		if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), data) || h.Lost() || h.Served() != (Served{Bytes: 4096, Total: 4096, Requests: 2}) {
			t.Errorf("ignored Range: HTTP %d, %d bytes, %+v", w.Code, w.Body.Len(), h.Served())
		}
		knownLength = false
		if w := get("bytes=0-0"); !bytes.Equal(w.Body.Bytes(), data) || h.Served().Bytes != int64(len(data)) {
			t.Errorf("full replay without length: %+v", h.Served())
		}
	})
}
