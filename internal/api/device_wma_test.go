package api

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestDeviceWMAMP3Setting(t *testing.T) {
	s, admin := newServer(t)
	ctx := t.Context()
	_, err := s.Store.SyncDevices(ctx, []store.DiscoveredDevice{
		{DeviceID: "d1", Hardware: "L05C"}, {DeviceID: "d2", Hardware: "L05C"},
	}, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	const path = "/api/devices/d1"
	if s.RegisteredRoutes()["PATCH /api/devices/{id}"] != RouteAdmin {
		t.Fatal("speaker settings must require an administrator")
	}
	patch := func(id, who string, value any, status int) map[string]any {
		t.Helper()
		rec, body := doJSON(t, h, "PATCH", id, who, map[string]any{"wma_mp3": value})
		if rec.Code != status {
			t.Fatal(rec.Code, body)
		}
		return body
	}
	check := func(on bool) {
		t.Helper()
		rec, body := doJSON(t, h, "GET", "/api/devices", admin, nil)
		devices, ok := body["devices"].([]any)
		if rec.Code != 200 || !ok || len(devices) != 2 {
			t.Fatal(rec.Code, body)
		}
		for _, item := range devices {
			d := item.(map[string]any)
			if d["wma_mp3"] != (on && d["device_id"] == "d1") || d["mp3"] != true {
				t.Fatal(d)
			}
		}
	}
	patch(path, "", true, 401)
	patch(path, admin, "true", 400)
	patch("/api/devices/missing", admin, true, 404)
	check(false)
	for _, on := range []bool{true, false} {
		if d := patch(path, admin, on, 200); d["wma_mp3"] != on || d["mp3"] != true {
			t.Fatal(d)
		}
		check(on)
		d, err := s.Store.Device(ctx, "d1")
		if err != nil || d.MP3 || d.MP3Off {
			t.Fatal("changed the lossless default", err, d)
		}
	}
}

func TestSpeakerTestWMAUsesDeviceChoice(t *testing.T) {
	s, _ := newServer(t)
	s.Stream = stream.New("http://music.example.com", t.TempDir())
	s.Stream.RemotePrefixes = []string{"fn:"}
	s.Stream.Remote = func(string) (stream.Opener, string) {
		return func(context.Context, string) (*http.Response, error) {
			t.Fatal("unexpected source read")
			return nil, nil
		}, ".wma"
	}
	song := store.TrackRow{Path: "fn:sample", GUID: "sample", Format: "wma", DurationMS: 60000}
	d := store.Device{Hardware: "L05C"}
	h, converted, err := s.speakerTestSong(t.Context(), d, song)
	if err != nil || converted || h == nil || !strings.HasSuffix(h.URL, ".wma") {
		t.Fatal(h, converted, err)
	}
	d.WMAMP3, d.MP3Off = true, true
	if h, converted, err = s.speakerTestSong(t.Context(), d, song); err == nil || h != nil || converted {
		t.Fatal("conversion unavailable, expected no audio", h, converted, err)
	}
}
