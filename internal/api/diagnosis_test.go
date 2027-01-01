package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"trackferry/internal/diagnosis"
	"trackferry/internal/library"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

type decoderSpeaker struct{ *house }

func (sp decoderSpeaker) PlayURL(ctx context.Context, id, model, u string) error {
	if strings.HasSuffix(u, ".mp3") {
		return sp.house.PlayURL(ctx, id, model, u)
	}
	resp, err := http.Get(u)
	if err == nil {
		resp.Body.Close()
	}
	return err
}

func TestDiagnosisReplaysTheFailedSelection(t *testing.T) {
	s, sp, _, admin := announceServer(t)
	s.Live = live.New()
	ctx := t.Context()
	_, err := s.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1", Hardware: "L05B", Firmware: "1.42.3", Name: "SECRET"}}, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SetDeviceMP3(ctx, "d1", false); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(s.Config.MusicDir, "SECRET.flac"), []byte("flac sample"), 0600); err != nil {
		t.Fatal(err)
	}
	s.Library = library.New(s.Config.MusicDir, s.Store, s.Log)
	if err := s.Library.Scan(ctx); err != nil || s.Library.Size() != 1 {
		t.Fatal(err, s.Library.Size())
	}
	ff := filepath.Join(t.TempDir(), "ffmpeg")
	if err := os.WriteFile(ff, []byte("#!/bin/sh\nfor arg; do out=$arg; done\nprintf converted > \"$out\"\n"), 0755); err != nil {
		t.Fatal(err)
	}
	s.Stream.MP3 = stream.NewMP3(ff, t.TempDir(), 0)
	timing := takeover.DefaultTiming
	timing.Guard, timing.Poll, timing.Settle, timing.MaxWatch = 150*time.Millisecond, 20*time.Millisecond, time.Millisecond, 250*time.Millisecond
	s.Engine = takeover.New(decoderSpeaker{sp}, s.Store, s.Log, timing)
	h := s.Handler()
	const path = "/api/devices/d1/takeover-test"
	code, v := ask(t, h, "POST", path, admin, []byte(`{"source":"library"}`))
	if code != 202 {
		t.Fatal(v)
	}
	id := int64(v["id"].(float64))
	var run store.TakeoverRun
	for end := time.Now().Add(4 * time.Second); time.Now().Before(end); time.Sleep(10 * time.Millisecond) {
		run, err = s.Store.Run(ctx, id)
		if err != nil {
			t.Fatal(err)
		}
		if run.Outcome != store.OutcomeRunning {
			break
		}
	}
	d := run.Diagnosis
	if d == nil || d.Code != "F01" || d.Action != "mp3" || d.TrackID <= 0 || !strings.Contains(d.Copy, "1.42.3") || !strings.Contains(d.Copy, "11 B") || strings.Contains(d.Copy, "SECRET") || strings.Contains(d.Copy, "127.0.0.1") {
		t.Fatal(run, d)
	}
	check := func(action string) (int, map[string]any) {
		return ask(t, h, "POST", path, admin, []byte(fmt.Sprintf(`{"source":"check","action":%q,"run_id":%d}`, action, id)))
	}
	if code, _ := check("tone"); code != 409 {
		t.Fatal(code)
	}
	code, v = check("mp3")
	if code != 200 {
		t.Fatal(v)
	}
	device, _ := s.Store.Device(ctx, "d1")
	run, _ = s.Store.Run(ctx, id)
	if !device.MP3 || run.Diagnosis.Check == nil || run.Diagnosis.Check.Code != "S01" || !strings.Contains(run.Diagnosis.Copy, "S01") || run.Diagnosis.Copy != v["copy"] {
		t.Fatal(device, v, run)
	}
	sp.mu.Lock()
	defer sp.mu.Unlock()
	if string(sp.got["d1"]) != "converted" {
		t.Fatal(sp.got)
	}
}

func TestProbeAndScanDiagnosticsExcludeRawInput(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.Error(w, "SECRET", 403) }))
	defer server.Close()
	_, d := probeAddress(t.Context(), server.URL+"/SECRET")
	if d.Code != "A03" || !strings.Contains(d.Copy, "403") {
		t.Fatal(d)
	}
	b, _ := json.Marshal(d)
	if strings.Contains(string(b), "SECRET") || strings.Contains(string(b), "127.0.0.1") {
		t.Fatal(string(b))
	}
	_, d = probeAddress(t.Context(), server.URL)
	if d.Action != "address" {
		t.Fatal(d)
	}
	s, _, _, _ := announceServer(t)
	r := store.TakeoverRun{Kind: "test", DeviceID: "d1"}
	if err := s.Store.StartRun(t.Context(), &r); err != nil {
		t.Fatal(err)
	}
	r.Diagnosis = diagnosis.New("A02", "a", "b", "c", "probe", "test")
	if err := s.Store.SaveRecheck(t.Context(), r.ID, d); err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SaveRun(t.Context(), &r); err != nil {
		t.Fatal(err)
	}
	got, _ := s.Store.Run(t.Context(), r.ID)
	if got.Diagnosis.Check == nil || got.Diagnosis.Check.Copy != d.Copy {
		t.Fatal(got)
	}
}
