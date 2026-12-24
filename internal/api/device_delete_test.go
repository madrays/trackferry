package api

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"trackferry/internal/aimode"
	"trackferry/internal/alarm"
	"trackferry/internal/store"
)

func TestDeleteSpeakerThatLeftTheAccount(t *testing.T) {
	s, tok := newServer(t)
	ctx := t.Context()
	aiPath := filepath.Join(t.TempDir(), "ai.json")
	if err := os.WriteFile(aiPath, []byte(`{"enabled":true,"phrase":"超级变化形态","devices":[{"id":"d1","continuous":true}]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	var err error
	if s.AI, err = aimode.New(aiPath, nil, nil, s.Store.Device); err != nil {
		t.Fatal(err)
	}
	s.Alarms = alarm.NewService(s.Store, alarm.NewCalendar(t.TempDir()), s.Log)
	h := s.Handler()
	t.Parallel()
	if _, err := s.Store.SetDeviceMode(ctx, "d1", store.ModeTakeover); err != nil {
		t.Fatal(err)
	}
	old, err := s.Store.CreateAlarm(ctx, store.Alarm{Name: "早安", Enabled: true, DeviceID: "d1", RepeatKind: "once", SourceKind: "favorites", SourceRef: "{}", EndMode: "once"}, time.Now())
	if err != nil {
		t.Fatal(err)
	}

	if rec, body := doJSON(t, h, http.MethodDelete, "/api/devices/d1", tok, nil); rec.Code != http.StatusConflict || body["error"] != "in_account" {
		t.Fatalf("still in the account: %d %v", rec.Code, body)
	}
	if v := s.AI.View(); len(v.Config.Devices) != 1 {
		t.Fatal("a refused deletion changed the AI settings")
	}

	if _, err := s.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d2", Name: "书房", Hardware: "LX06", Presence: "online"}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	// 旧客户端不看 in_account，也不该把它当成在线、接管。库里的设置不变。
	_, body := do(t, h, "/api/devices", tok)
	for _, x := range body["devices"].([]any) {
		if d := x.(map[string]any); d["device_id"] == "d1" && (d["presence"] != "offline" || d["mode"] != "off" || d["in_account"] != false) {
			t.Fatalf("gone speaker shown as %v", d)
		}
	}
	if d, _ := s.Store.Device(ctx, "d1"); d.Mode != store.ModeTakeover {
		t.Fatalf("kept mode %q", d.Mode)
	}

	// 不能再设为闹钟目标；原来留在上面的可以关掉，也可以换一台。
	set := func(method, path, dev string, on bool) int {
		rec, _ := doJSON(t, h, method, path, tok, map[string]any{"name": "早安", "enabled": on, "device_id": dev, "hour": 7, "repeat_kind": "once", "source_kind": "favorites", "end_mode": "once"})
		return rec.Code
	}
	if c := set(http.MethodPost, "/api/alarms", "d1", true); c != http.StatusConflict {
		t.Fatalf("new alarm on a gone speaker: %d", c)
	}
	path := "/api/alarms/" + strconv.FormatInt(old.ID, 10)
	for _, step := range []struct {
		dev  string
		on   bool
		want int
	}{{"d1", false, 200}, {"d1", true, 409}, {"d2", true, 200}, {"d1", true, 409}} {
		if c := set(http.MethodPut, path, step.dev, step.on); c != step.want {
			t.Fatalf("%+v: %d", step, c)
		}
	}

	remove := func() int {
		req := httptest.NewRequest(http.MethodDelete, "/api/devices/d1", nil)
		req.Header.Set("Authorization", "Bearer "+tok)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code
	}
	if c := remove(); c != http.StatusNoContent {
		t.Fatalf("delete: %d", c)
	}
	if v := s.AI.View(); len(v.Config.Devices) != 0 || v.Config.Enabled {
		t.Fatalf("AI settings %+v", v.Config)
	}
	if c := remove(); c != http.StatusNotFound {
		t.Fatalf("again: %d", c)
	}
}
