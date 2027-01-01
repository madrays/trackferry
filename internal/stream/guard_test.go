package stream

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestGuardMeasuresResponsesNotOffsetsOrProbes(t *testing.T) {
	s := New("http://localhost", t.TempDir())
	h, err := s.Tone()
	if err != nil {
		t.Fatal(err)
	}
	h.BeginGuard()
	for _, r := range []struct{ verb, rng string }{{"GET", "bytes=500-999"}, {"HEAD", ""}, {"GET", "bytes=0-0"}} {
		req := httptest.NewRequest(r.verb, h.Path, nil)
		req.Header.Set("Range", r.rng)
		s.ServeHTTP(httptest.NewRecorder(), req)
	}
	x := h.EndGuard()
	if len(x) != 3 || x[0].Bytes != 500 || x[0].Expected != 500 || x[0].Interrupted || x[0].Probe || !x[1].Probe || !x[2].Probe || x[2].Bytes != 1 {
		t.Fatal(x)
	}
	h, err = s.Proxy(func(context.Context, string) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Length": {"10"}, "Content-Type": {"audio/flac"}}, Body: io.NopCloser(strings.NewReader("first"))}, nil
	}, "", time.Second)
	if err != nil {
		t.Fatal(err)
	}
	h.BeginGuard()
	s.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", h.Path, nil))
	x = h.EndGuard()
	if len(x) != 1 || x[0].Bytes != 5 || x[0].Expected != 10 || !x[0].Interrupted || x[0].MediaType != "audio/flac" {
		t.Fatal(x)
	}
}
