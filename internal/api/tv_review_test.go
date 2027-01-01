package api

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"

	"trackferry/internal/tv"
)

func TestTVOnlineBodies(t *testing.T) {
	s, _, _ := listServer(t, 5)
	items := make([]tv.Ref, tv.MaxQueue)
	for i := range items {
		items[i] = tv.Ref{Online: fmt.Sprintf("demo:%d", i), Title: strings.Repeat("曲", 24), Artist: strings.Repeat("演唱者", 4)}
	}
	for _, route := range []string{"resolve", "sync", "handoff", "commands"} {
		t.Run(route, func(t *testing.T) {
			s.Remote = tv.NewRemote()
			value := map[string]any{"items": items}
			switch route {
			case "sync":
				value = map[string]any{"epoch": "e", "sequence": 1, "playback": tv.Playback{Count: len(items), Queue: items, Current: items[0], Phase: "playing", Entry: "n", Revision: "q"}}
			case "handoff":
				value["target_type"] = "tv"
				value["target_id"] = "away"
			case "commands":
				value["action"] = "load"
			}
			data, _ := json.Marshal(value)
			t.Log(len(data))
			r := httptest.NewRequest("POST", "/", bytes.NewReader(data))
			r = r.WithContext(withPrincipal(r.Context(), Principal{Kind: PrincipalSystem}))
			s.Remote.Sync("away", tv.Heartbeat{Epoch: "e", Sequence: 1})
			w := httptest.NewRecorder()
			switch route {
			case "resolve":
				s.tvResolve(w, r)
			case "sync":
				s.tvSync(w, r.WithContext(context.WithValue(r.Context(), tvDeviceKey{}, "paired")))
			case "handoff":
				s.clientHandoff(w, r)
			case "commands":
				r.SetPathValue("id", "away")
				s.tvCommand(w, r)
			}
			if (route == "resolve" || route == "sync") && w.Code != 200 || (route == "handoff" || route == "commands") && w.Code != 202 {
				t.Fatalf("%d %.150s", w.Code, w.Body)
			}
		})
	}
}

func TestTVClippedMissingAndGuardedPause(t *testing.T) {
	s, _, token := listServer(t, 5)
	s.Remote = tv.NewRemote()
	h := s.Handler()
	report := func(seq int64, entry, done string) *tv.Command {
		beat := tv.Heartbeat{Epoch: "e", Sequence: seq, Playback: tv.Playback{Revision: "r", Entry: entry}}
		if done != "" {
			beat.Result = &tv.Result{ID: done, State: "done"}
		}
		return s.Remote.Sync("paired", beat).Command
	}
	report(1, "", "")
	send := func(query, body string, want int) {
		t.Helper()
		got := call(h, "POST", "/api/tv/outputs/paired/commands"+query, token, body)
		if got.Code != want {
			t.Fatalf("%d %.150s", got.Code, got.Body)
		}
	}
	send("?total=170000", `{"action":"load","items":[{"id":1},{"id":9999},{"id":1},{"id":2}],"index":2}`, 202)
	cmd := report(2, "", "")
	if cmd == nil || len(cmd.Items) != 3 || cmd.Index != 1 || cmd.Items[1].ID != 1 || cmd.Total != 170000 {
		t.Fatalf("%+v", cmd)
	}
	report(3, "heard", cmd.ID)
	undo := `{"action":"pause","load_id":"` + cmd.ID + `"}`
	send("", undo, 202)
	pause := report(4, "heard", "")
	if pause == nil || pause.Entry != "heard" || pause.Revision != "r" {
		t.Fatal(pause)
	}
	report(5, "new", pause.ID)
	send("", undo, 409)
	send("?total=170000", `{"action":"load","items":[{"id":1},{"id":9999}],"index":1}`, 404)
	send("", `{"action":"load","items":[{"id":1},{"id":9999}],"index":0}`, 404)
}

func TestTVQueueBodyBounds(t *testing.T) {
	s, _, _ := listServer(t, 5)
	for _, bad := range []string{
		`{"items":[{"id":1}]` + strings.Repeat(" ", 2<<20+2048) + "}",
		`{"items":[` + strings.Repeat(`{"id":1},`, tv.MaxQueue) + `{"id":1}]}`,
		`{"items":[{"id":1,"unknown":1}]}`,
	} {
		w := httptest.NewRecorder()
		s.tvResolve(w, httptest.NewRequest("POST", "/", strings.NewReader(bad)))
		if w.Code != 400 {
			t.Fatal(w.Code)
		}
	}
}
