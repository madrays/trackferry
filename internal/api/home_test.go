package api

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"trackferry/internal/home"
	"trackferry/internal/intent"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/takeover"
	"trackferry/internal/xiaomi"
)

type quietSpeaker struct {
	takeover.Speaker
	mu     sync.Mutex
	ops    []string
	volume int
	err    error
}

func (q *quietSpeaker) PlayerOp(_ context.Context, _, op string) error {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.ops = append(q.ops, op)
	return q.err
}

func (q *quietSpeaker) PlayStatus(context.Context, string) (xiaomi.PlayStatus, error) {
	return xiaomi.PlayStatus{Volume: 25}, nil
}

func (q *quietSpeaker) SetVolume(_ context.Context, _ string, v int) error {
	q.volume = v
	return q.err
}

func homeServer(t *testing.T) (*Server, string, *quietSpeaker) {
	s, tok := newServer(t)
	sp := &quietSpeaker{}
	log := slog.New(slog.DiscardHandler)
	s.Engine = takeover.New(sp, s.Store, log, takeover.DefaultTiming)
	s.Home = home.New(home.Source{Hub: live.New(), Devices: s.Store.Devices, Pending: s.Store.PendingVolumes,
		Status: func(context.Context, string) (xiaomi.PlayStatus, error) { return xiaomi.PlayStatus{Volume: 25}, nil }}, log, home.DefaultCadence)
	if _, err := s.Store.SetDeviceMode(context.Background(), "d1", store.ModeObserve); err != nil {
		t.Fatal(err)
	}
	return s, tok, sp
}

func call(h http.Handler, method, path, token, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestHomeEndpointIsOffAndHasItsOwnToken(t *testing.T) {
	t.Parallel()
	s, admin, _ := homeServer(t)
	h := s.Handler()
	if c := call(h, "GET", "/api/ha/state", admin, "").Code; c != 404 {
		t.Fatal("off by default", c)
	}
	if c := call(h, "GET", "/api/home", "", "").Code; c != 401 {
		t.Fatal(c)
	}
	call(h, "PUT", "/api/home", admin, `{"enabled":true}`)
	if c := call(h, "GET", "/api/ha/state", admin, "").Code; c != 401 {
		t.Fatal("the admin token opens it", c)
	}
	token := func() string {
		var out struct{ Token string }
		json.Unmarshal(call(h, "POST", "/api/home/token", admin, "").Body.Bytes(), &out)
		return out.Token
	}
	tok := token()
	rec := call(h, "GET", "/api/ha/state", tok, "")
	var snap home.Snapshot
	if err := json.Unmarshal(rec.Body.Bytes(), &snap); err != nil || rec.Code != 200 || len(snap.Speakers) != 1 || *snap.Speakers[0].Volume != 25 {
		t.Fatal(rec.Code, rec.Body)
	}
	for _, p := range []string{"/api/status", "/api/home", "/api/devices"} {
		if c := call(h, "GET", p, tok, "").Code; c != 401 {
			t.Fatal(p, c)
		}
	}
	if v, _ := s.Store.Setting(context.Background(), haToken); v == "" || strings.Contains(v, tok) {
		t.Fatal("stored in the clear")
	}
	again := token()
	if c := call(h, "GET", "/api/ha/state", tok, "").Code; c != 401 {
		t.Fatal("old token", c)
	}
	call(h, "PUT", "/api/home", admin, `{"enabled":false}`)
	if c := call(h, "GET", "/api/ha/state", again, "").Code; c != 404 {
		t.Fatal(c)
	}
}

func TestHomeEventsEndWhenSwitchedOff(t *testing.T) {
	t.Parallel()
	s, admin, _ := homeServer(t)
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	h := s.Handler()
	call(h, "PUT", "/api/home", admin, `{"enabled":true}`)
	var out struct{ Token string }
	json.Unmarshal(call(h, "POST", "/api/home/token", admin, "").Body.Bytes(), &out)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", srv.URL+"/api/ha/events", nil)
	req.Header.Set("Authorization", "Bearer "+out.Token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil || resp.StatusCode != 200 {
		t.Fatal(err, resp)
	}
	defer resp.Body.Close()
	sc := bufio.NewScanner(resp.Body)
	first := ""
	for sc.Scan() {
		if v, ok := strings.CutPrefix(sc.Text(), "event: "); ok && first == "" {
			first = v
			call(h, "PUT", "/api/home", admin, `{"enabled":false}`)
		}
	}
	if sc.Err() != nil || first != "snapshot" {
		t.Fatal(sc.Err(), first)
	}
}

func TestControl(t *testing.T) {
	t.Parallel()
	s, admin, sp := homeServer(t)
	h := s.Handler()
	press := func(id, body string, want int, kind string) {
		t.Helper()
		rec := call(h, "POST", "/api/devices/"+id+"/control", admin, body)
		if rec.Code != want || !strings.Contains(rec.Body.String(), kind) {
			t.Fatal(body, rec.Code, rec.Body)
		}
	}
	press("d1", `{"action":"pause"}`, 204, "")
	press("d1", `{"action":"volume","volume":33}`, 204, "")
	press("d1", `{"action":"volume"}`, 400, "bad_volume")
	press("d1", `{"action":"volume","volume":101}`, 400, "bad_volume")
	press("d1", `{"action":"dance"}`, 400, "bad_action")
	press("nope", `{"action":"play"}`, 404, "no_device")
	press("d1", `{"action":"wake"}`, 409, "cannot_wake") // no did known
	sp.err = errors.New("x")
	press("d1", `{"action":"play"}`, 502, "not_done")
	s.Store.SetDeviceMode(context.Background(), "d1", store.ModeOff)
	press("d1", `{"action":"play"}`, 409, "device_off")
	if len(sp.ops) != 2 || sp.ops[0] != "pause" || sp.volume != 33 {
		t.Fatal(sp.ops, sp.volume)
	}
	if c := call(h, "POST", "/api/devices/d1/control", "", `{"action":"play"}`).Code; c != 401 {
		t.Fatal(c)
	}
}

func TestSpeakerPauseWithoutRun(t *testing.T) {
	t.Parallel()
	s, _, _, admin, key := haServer(t)
	acct := linkAccount(t, s, "")
	h := s.Handler()
	for _, tc := range []struct {
		id       string
		position int64
		want     string
	}{
		{"", 0, home.Paused},
		{"", 43000, home.Paused},
		{xiaomi.OurAudioID, 43000, home.Idle},
		{"77", 0, home.Paused},
		{"77", 43000, home.Paused},
	} {
		detail := map[string]any{"duration": 268667, "position": tc.position}
		if tc.id != "" {
			detail["audio_id"] = tc.id
		}
		info, _ := json.Marshal(map[string]any{"status": xiaomi.PlayPaused, "volume": 30, "play_song_detail": detail})
		data, _ := json.Marshal(map[string]string{"info": string(info)})
		acct.list.Store(string(data))
		s.Home = home.New(home.Source{Hub: s.Dispatcher.Live, Devices: s.Store.Devices, Pending: s.Store.PendingVolumes, Status: s.Xiaomi.PlayStatus}, s.Log, home.DefaultCadence)
		rec, body := do(t, h, "/api/devices/d1/control", admin)
		if rec.Code != 200 || body["state"] != tc.want || body["volume"] != float64(30) {
			t.Errorf("control audio %q: HTTP %d %v", tc.id, rec.Code, body)
		}
		x := speakerOf(t, h, key, "d1")
		if x.State != tc.want || x.Volume == nil || *x.Volume != 30 || x.PlayID != nil || x.TrackID != nil {
			t.Errorf("HA audio %q: %+v", tc.id, x)
		}
		if tc.want == home.Idle && (x.DurationMS != nil || x.PositionMS != nil || x.PositionAt != nil) {
			t.Error("idle speaker reported old progress")
		}
	}
}

func TestSpeakerStopAndNativePause(t *testing.T) {
	t.Parallel()
	for _, action := range []string{"button", "observe", "takeover"} {
		t.Run(action, func(t *testing.T) {
			s, _, _, admin, key := haServer(t)
			const paused = `{"info":"{\"status\":2,\"volume\":30,\"play_song_detail\":{\"duration\":268667,\"position\":0}}"}`
			acct := linkAccount(t, s, paused)
			s.Home = home.New(home.Source{Hub: s.Dispatcher.Live, Devices: s.Store.Devices, Pending: s.Store.PendingVolumes, Status: s.Xiaomi.PlayStatus}, s.Log, home.DefaultCadence)
			s.Dispatcher.OnStop = s.Home.Stopped
			s.Engine.Playback = s.Home
			s.Dispatcher.Allowed = func(string) bool { return true }
			h := s.Handler()
			check := func(want string) {
				t.Helper()
				rec, body := do(t, h, "/api/devices/d1/control", admin)
				x := speakerOf(t, h, key, "d1")
				if rec.Code != 200 || body["state"] != want || x.State != want || x.Volume == nil || *x.Volume != 30 || x.PlayID != nil || x.TrackID != nil || x.Title != nil || x.Queue != nil {
					t.Fatalf("want %s, control %v, HA %+v", want, body, x)
				}
				if want == home.Idle && (x.DurationMS != nil || x.PositionMS != nil || x.PositionAt != nil || x.SourceKind != nil) {
					t.Fatalf("residual progress: %+v", x)
				}
				if want == home.Paused && (x.DurationMS == nil || *x.DurationMS != 268667 || x.PositionMS == nil || *x.PositionMS != 0) {
					t.Fatalf("missing pause progress: %+v", x)
				}
			}
			check(home.Paused)
			if action == "button" {
				if r := call(h, "POST", "/api/ha/speakers/d1/control", key, `{"action":"stop"}`); r.Code != 204 {
					t.Fatal(r.Code, r.Body)
				}
			} else {
				if _, err := s.Store.SetDeviceMode(t.Context(), "d1", action); err != nil {
					t.Fatal(err)
				}
				voice := func(query string, stale bool) {
					in := intent.Spoken(query)
					s.Dispatcher.OnCommand(t.Context(), store.Command{DeviceID: "d1", Query: query, IntentKind: in.Kind, IntentControl: in.Control, Stale: stale, UpstreamMS: time.Now().UnixMilli()}, "LX06", action)
				}
				voice("暂停", false)
				voice("停止", true)
				check(home.Paused)
				voice("停止", false)
			}
			check(home.Idle)
			check(home.Idle)
			acct.list.Store(`{"info":"{\"status\":1,\"volume\":30}"}`)
			if _, b := do(t, h, "/api/devices/d1/control", admin); b["state"] != home.Playing {
				t.Fatal(b)
			}
			acct.list.Store(paused)
			check(home.Paused)
		})
	}
}

func TestSpeakerStopThenAnnounce(t *testing.T) {
	t.Parallel()
	s, sp, h, admin, key := haServer(t)
	const paused = `{"info":"{\"status\":2,\"volume\":30,\"play_song_detail\":{\"duration\":268667,\"position\":0}}"}`
	account := linkAccount(t, s, paused)
	s.Engine.Playback = s.Home
	const path = "/api/devices/d1/control"
	if rec := call(h, "POST", path, admin, `{"action":"stop"}`); rec.Code != 204 {
		t.Fatal(rec.Code, rec.Body)
	}
	check := func(want string) {
		t.Helper()
		if rec, body := do(t, h, path, admin); rec.Code != 200 || body["state"] != want || body["queue"] != nil {
			t.Fatalf("want %s without queue, got HTTP %d %v", want, rec.Code, body)
		}
	}
	check(home.Idle)
	code, job := ask(t, h, "POST", "/api/announce?device=d1&chime=0", admin, speech(time.Second, 0.2))
	if code != http.StatusAccepted {
		t.Fatal(code, job)
	}
	// Read the speaker while it is playing the message, with HA disconnected.
	for end := time.Now().Add(5 * time.Second); ; time.Sleep(10 * time.Millisecond) {
		if p, _ := sp.PlayStatus(t.Context(), "d1"); p.Playing() {
			break
		}
		if time.Now().After(end) {
			t.Fatal("announcement did not start")
		}
	}
	account.list.Store(`{"info":"{\"status\":1,\"volume\":30}"}`)
	check(home.Playing)
	if x := finished(t, h, "/api/announce/"+job["id"].(string), admin)[0].(map[string]any); x["state"] != announceDone || x["resumed"] == true {
		t.Fatal(x)
	}
	account.list.Store(paused)
	check(home.Idle)
	if x := speakerOf(t, h, key, "d1"); x.State != home.Idle || x.Queue != nil || x.PlayID != nil || x.PositionMS != nil {
		t.Fatalf("HA after reconnect: %+v", x)
	}
}
