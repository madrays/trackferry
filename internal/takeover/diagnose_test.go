package takeover

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

func TestDiagnosisUsesResponseEvidence(t *testing.T) {
	for _, tt := range []struct {
		code, action, media string
		size                int
		probe, tone, ffmpeg bool
		err                 error
	}{
		{"F01", "mp3", "audio/flac", 10, false, false, true, nil},
		{"F02", "", "audio/flac", 10, false, false, false, nil},
		{"T01", "tone", "audio/mpeg", 10, false, false, true, nil},
		{"T01", "tone", "audio/flac", 10, true, false, true, nil},
		{"T02", "tone", "audio/flac", 5, false, false, true, nil},
		{"S03", "", "audio/mp4", 10, false, true, false, nil},
		{"X01", "xiaomi", "", 0, false, false, false, &xiaomi.Error{Kind: xiaomi.KindAuth, Detail: "SECRET"}},
		{"X02", "tone", "", 0, false, false, false, &xiaomi.Error{Kind: xiaomi.KindUpstream, Detail: "SECRET", Code: 333}},
	} {
		t.Run(tt.code, func(t *testing.T) {
			srv := stream.New("https://SECRET.example.org", t.TempDir())
			h, err := srv.Proxy(func(context.Context, string) (*http.Response, error) {
				return &http.Response{StatusCode: 200, Header: http.Header{"Content-Length": {"10"}, "Content-Type": {tt.media}}, Body: io.NopCloser(strings.NewReader(strings.Repeat("a", tt.size)))}, nil
			}, "SECRET", time.Second)
			if err != nil {
				t.Fatal(err)
			}
			h.BeginGuard()
			tr := Track{URL: h.URL, Fetched: h.Fetched(), handle: h, ffmpeg: tt.ffmpeg, Original: store.TrackRow{Path: "SECRET", ID: 1, Format: "flac", Bits: 24, SampleRate: 96000, Size: 10}}
			if tt.tone {
				tr.Duration = 10 * time.Second
				tr.Original = store.TrackRow{}
			}
			run := store.TakeoverRun{Kind: "test", Source: "SECRET", DeviceName: "SECRET", DeviceID: "SECRET", StartedMS: time.Now().UnixMilli() - 500, Outcome: store.OutcomeFetched}
			if tt.err != nil {
				run.Outcome = store.OutcomeFailed
			} else {
				verb := "GET"
				if tt.probe {
					verb = "HEAD"
				}
				srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(verb, h.URL, nil))
			}
			run.FinishedMS = time.Now().UnixMilli() + 500
			r := &runner{run: &run, req: Request{Hardware: "L05B", Track: tr}, e: &Engine{}}
			o := observation{firmware: "SECRET"}
			o.Attempts = []PushAttempt{{API: xiaomi.PlayAPIURL, Profile: InspectStreamURL(h.URL), Err: tt.err}}
			for _, at := range []int64{100, 120, 140} {
				o.poll(at, reading(xiaomi.PlayStatus{Volume: 42, AudioID: "SECRET", Position: 111}, nil))
			}
			o.add(200, reading(xiaomi.PlayStatus{}, errors.New("SECRET")))
			d := o.report(r, nil, h.URL)
			b, _ := json.Marshal(d)
			if len(d.Timeline) < 2 || !strings.Contains(d.Timeline[0], "–") || strings.Count(d.Copy, "111/") != 3 {
				t.Fatal(d.Timeline, d.Copy)
			}
			if d.Code != tt.code || d.Action != tt.action || strings.Contains(string(b), "SECRET") || !strings.Contains(d.Copy, "111/") || !strings.Contains(d.Copy, "+100ms") {
				t.Fatal(string(b))
			}
		})
	}
}
