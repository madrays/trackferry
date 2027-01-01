package stream

import (
	"net/http/httptest"
	"testing"
	"testing/synctest"
	"time"
)

func TestProbeBeforeDownloadAndAfterExpiry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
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
		time.Sleep(ToneLength)
		fetch("GET", "bytes=0-0", 206)
		fetch("GET", "bytes=5-5", 206)
		if _, n := h.First(); n != 3 || h.Served() != (Served{}) {
			t.Errorf("requests %d, served %+v", n, h.Served())
		}
		fetch("GET", "", 200)
		select {
		case <-h.Restarted():
			t.Error("first download treated as replay")
		default:
		}
		time.Sleep(ToneLength)
		fetch("GET", "bytes=0-", 206)
		select {
		case <-h.Restarted():
		default:
			t.Fatal("missed true replay")
		}
		p.ExpirePending(1)
		fetch("HEAD", "", 410)
		fetch("GET", "bytes=0-0", 410)
	})
}
