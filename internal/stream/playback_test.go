package stream

import (
	"net/http/httptest"
	"testing"
)

func TestExpiredPushStaysGoneAcrossRoutes(t *testing.T) {
	srv := New("http://music.example.com", t.TempDir())
	var speaker Playback
	route := func(id int64) *Handle {
		h, err := srv.Tone()
		if err != nil {
			t.Fatal(err)
		}
		h.Bind(&speaker, id)
		return h
	}
	old := route(1)
	speaker.Confirm(1)
	first, alt := route(2), route(2)
	latest := route(7)
	speaker.ExpirePending(7)
	speaker.Confirm(2) // late status must not revive the earlier pending push
	speaker.Confirm(7)
	retry := route(7) // another route became ready late
	check := func(h *Handle, want int) {
		t.Helper()
		w := httptest.NewRecorder()
		srv.ServeHTTP(w, httptest.NewRequest("GET", h.URL, nil))
		if w.Code != want || (w.Body.Len() == 0) != (want == 410) {
			t.Fatalf("want %d, got %d with %d bytes", want, w.Code, w.Body.Len())
		}
	}
	for _, h := range []*Handle{first, alt, latest, retry} {
		check(h, 410)
	}
	next := route(9)
	speaker.Confirm(9)
	speaker.ExpirePending(9)
	check(old, 200)
	check(next, 200)
	check(first, 410)
	check(latest, 410)
}

func TestReplacementDuringDownload(t *testing.T) {
	srv := New("http://music.example.com", t.TempDir())
	h, err := srv.Tone()
	if err != nil {
		t.Fatal(err)
	}
	var speaker Playback
	h.Bind(&speaker, 1)
	speaker.Confirm(1)
	h.Watch(func(s Served) {
		if s.Open && s.Bytes > 0 {
			speaker.Confirm(17)
			speaker.Confirm(17)
			speaker.Confirm(1)
		}
	})
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, httptest.NewRequest("GET", h.URL, nil))
	if got := h.Served(); rec.Body.Len() == 0 || int64(rec.Body.Len()) != got.Total || got.Open {
		t.Fatalf("previous download interrupted: %+v", got)
	}
	h.Watch(func(s Served) {
		if s.Open && s.Bytes > 0 {
			speaker.Confirm(24)
		}
	})
	rec = httptest.NewRecorder()
	srv.ServeHTTP(rec, httptest.NewRequest("GET", h.URL, nil))
	if got := h.Served(); rec.Body.Len() == 0 || int64(rec.Body.Len()) >= got.Total || got.Open {
		t.Fatalf("expected a partial download: %+v", got)
	}
}
