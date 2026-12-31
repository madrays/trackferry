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
	speaker.ExpirePending(2)
	speaker.Confirm(2) // late status
	next := route(3)
	speaker.Confirm(3)
	speaker.ExpirePending(3)
	for h, want := range map[*Handle]int{old: 200, first: 410, alt: 410, next: 200} {
		w := httptest.NewRecorder()
		srv.ServeHTTP(w, httptest.NewRequest("GET", h.URL, nil))
		if w.Code != want || (w.Body.Len() == 0) != (want == 410) {
			t.Fatalf("want %d, got %d with %d bytes", want, w.Code, w.Body.Len())
		}
	}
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
