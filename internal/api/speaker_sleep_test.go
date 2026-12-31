package api

import (
	"encoding/json"
	"io"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/takeover"
)

func TestSpeakerSleepAPI(t *testing.T) {
	ctx := t.Context()
	s, script, _ := setupClientTestServer(t)
	s.Engine = takeover.New(&quietSpeaker{}, s.Store, s.Log, takeover.DefaultTiming)
	d := &takeover.Dispatcher{Engine: s.Engine, Store: s.Store}
	if err := s.Engine.StartSleepTimers(ctx, d, nil); err != nil {
		t.Fatal(err)
	}
	id := "guest/+音箱 1"
	if _, err := s.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: id}, {DeviceID: "d1"}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	phone := issueTestClientToken(t, h)
	path := "/api/devices/" + url.PathEscape(id) + "/sleep-timer"
	call := func(method, body, login string, headers map[string]string, want int) takeover.SleepTimer {
		t.Helper()
		resp := clientCall(h, method, path, login, body, headers, "")
		if resp.Code != want {
			t.Fatalf("%s: %d, want %d", method, resp.Code, want)
		}
		var state takeover.SleepTimer
		if want == 200 {
			if err := json.Unmarshal(resp.Body.Bytes(), &state); err != nil || state.ServerNowMS <= 0 || state.Revision == "" || resp.Header().Get("Cache-Control") != "no-store" {
				t.Fatal("bad snapshot", err)
			}
		}
		return state
	}
	call("GET", "", "", nil, 401)
	call("GET", "", phone, nil, 409)
	if _, err := s.Store.SetDeviceMode(ctx, id, store.ModeTakeover); err != nil {
		t.Fatal(err)
	}
	if idle := call("GET", "", phone, nil, 200); idle.State != "idle" || idle.Revision != "0" || idle.DeadlineMS != 0 {
		t.Fatal(idle)
	}
	before := time.Now()
	first := call("POST", `{"minutes":1440,"expected_revision":"0"}`, phone, nil, 200)
	// The deadline is chosen before SQLite commits and the server clock is
	// sampled after commit. Both must fall within this request.
	startMS := first.DeadlineMS - (24 * time.Hour).Milliseconds()
	if first.State != "active" || startMS < before.UnixMilli() || startMS > first.ServerNowMS || first.ServerNowMS > time.Now().UnixMilli() {
		t.Fatal(first)
	}
	for _, bad := range []string{`{}`, `{"minutes":null}`, `{"minutes":-1}`, `{"minutes":1441}`, `{"minutes":1.2}`, `{"minutes":"0"}`, `{"minutes":0,"expected_revision":null}`, `{"minutes":1,"minutes":0}`, `{"minutes":0}{}`, `{"minutes":0,"extra":1}`} {
		call("POST", bad, script, nil, 400)
	}
	call("POST", `{"minutes":0,"expected_revision":"0"}`, phone, nil, 409)
	got := call("GET", "", script, nil, 200)
	if got.Revision != first.Revision {
		t.Fatal("invalid write changed timer")
	}
	if resp := clientCall(h, "PUT", clientAPI+"/me/experience", phone, `{"mode":"local_player"}`, map[string]string{experienceHeader: "1"}, ""); resp.Code != 200 {
		t.Fatal(resp.Code)
	}
	call("GET", "", phone, nil, 403)
	call("POST", `{"minutes":0}`, phone, nil, 403)
	member, err := s.Store.CreateMember(ctx, "timer-member", "测试成员", store.AdminCredential{Hash: []byte{1}, Salt: []byte{1}, Iterations: 1})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Store.CreateSessionForUser(ctx, member.ID, "member-fixture", time.Now().Add(time.Hour), "浏览器"); err != nil {
		t.Fatal(err)
	}
	web := map[string]string{"Cookie": sessionCookie + "=member-fixture"}
	update := `{"minutes":15,"expected_revision":"` + first.Revision + `"}`
	call("POST", update, "", web, 403)
	web[csrfHeader] = csrfValue
	replacement := call("POST", update, "", web, 200)
	if replacement.Revision == first.Revision {
		t.Fatal("replacement reused revision")
	}
	call("POST", update, script, nil, 409)
	if _, err := s.Store.UpdateUserWithPolicy(ctx, member.ID, nil, nil, nil, store.LocalOnly); err != nil {
		t.Fatal(err)
	}
	call("GET", "", "", web, 403)
	failed := call("GET", "", script, nil, 200)
	if failed.State != "failed" || failed.Message == "" || failed.Revision == replacement.Revision {
		t.Fatal(failed)
	}
	if state := call("POST", `{"minutes":0}`, script, nil, 200); state.State != "idle" {
		t.Fatal(state)
	}
}

func TestSpeakerPauseSleepRevision(t *testing.T) {
	s, _, _, admin := announceServer(t)
	s.Live = s.Dispatcher.Live
	h := s.Handler()
	ctx := t.Context()
	if _, err := s.Store.SetDeviceMode(ctx, "d1", store.ModeTakeover); err != nil {
		t.Fatal(err)
	}
	if err := s.Engine.StartSleepTimers(ctx, s.Dispatcher, nil); err != nil {
		t.Fatal(err)
	}
	const timer = "/api/devices/d1/sleep-timer"
	const pause = "/api/devices/d1/handoff/pause"
	snapshot := func(method, body string) takeover.SleepTimer {
		t.Helper()
		rec := call(h, method, timer, admin, body)
		var p takeover.SleepTimer
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &p) != nil || p.Revision == "" {
			t.Fatal("bad timer response", rec.Code)
		}
		return p
	}
	check := func(rec *httptest.ResponseRecorder, status int, code string) {
		t.Helper()
		var out struct{ Error string }
		if rec.Code != status || json.Unmarshal(rec.Body.Bytes(), &out) != nil || out.Error != code {
			t.Fatalf("got %d %q, want %d %q", rec.Code, out.Error, status, code)
		}
	}
	idle := snapshot("GET", "")
	// Deliver the final field only after a second controller has changed the
	// timer. The handler must check the revision inside the device lock.
	rd, wr := io.Pipe()
	defer rd.Close()
	defer wr.Close()
	req := httptest.NewRequest("POST", pause, rd)
	req.Header.Set("Authorization", "Bearer "+admin)
	rec := httptest.NewRecorder()
	done := make(chan struct{})
	go func() { defer close(done); h.ServeHTTP(rec, req); rd.Close() }()
	if _, err := io.WriteString(wr, `{"run_id":1,`); err != nil {
		t.Fatal(err)
	}
	first := snapshot("POST", `{"minutes":15}`)
	next := snapshot("POST", `{"minutes":30,"expected_revision":"`+first.Revision+`"}`)
	if _, err := io.WriteString(wr, `"expected_sleep_revision":"`+idle.Revision+`"}`); err != nil {
		t.Fatal(err)
	}
	wr.Close()
	<-done
	check(rec, 409, "revision_conflict")
	check(call(h, "POST", pause, admin, `{"run_id":1,"expected_sleep_revision":"`+next.Revision+`"}`), 409, "revision_conflict")
	for _, bad := range []string{`null`, `42`, `""`} {
		check(call(h, "POST", pause, admin, `{"run_id":1,"expected_sleep_revision":`+bad+`}`), 400, "bad_json")
	}
	check(call(h, "POST", pause, admin, `{"run_id":1}`), 409, "moved")
	if got := snapshot("GET", ""); got.Revision != next.Revision || got.State != "active" {
		t.Fatal("pause modified timer")
	}
}
