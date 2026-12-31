package takeover

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"testing"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/live"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

type voiceSleepCall struct {
	dev     string
	minutes int
}

type voiceSleepStarter struct {
	heardStarter
	calls []voiceSleepCall
	err   error
}

func (s *voiceSleepStarter) SetSleepTimer(ctx context.Context, dev string, minutes int, member string, version *string) (SleepTimer, error) {
	s.calls = append(s.calls, voiceSleepCall{dev, minutes})
	if member != "" || version != nil || ctx.Err() != nil {
		return SleepTimer{}, errors.New("unexpected voice timer arguments")
	}
	return SleepTimer{}, s.err
}

func (s *voiceSleepStarter) Quiet(string) func(bool) {
	panic("timer must not mute the speaker")
}

// Read the persisted command back before dispatch, just as if it came from the observer.
func dispatchVoiceSleep(t *testing.T, d *Dispatcher, dev, mode, query string, at int64, stale bool) (store.Command, routing.Route) {
	t.Helper()
	ctx := t.Context()
	in := intent.Spoken(query)
	c := store.Command{DeviceID: dev, RequestKey: fmt.Sprint(at), Query: query,
		Answer: "收到", AnswerTypes: []string{"AUDIO"}, UpstreamMS: at, SeenMS: at + 1, Stale: stale,
		IntentKind: in.Kind, IntentControl: in.Control, Stage: store.StageObserved}
	if ok, err := d.Store.AddCommand(ctx, &c); err != nil || !ok {
		t.Fatal("record command", err)
	}
	read := func() store.Command {
		t.Helper()
		rows, err := d.Store.Commands(ctx, dev, 0, 1)
		if err != nil || len(rows) != 1 || rows[0].ID != c.ID {
			t.Fatal("read command", err)
		}
		return rows[0]
	}
	d.OnCommand(ctx, read(), "X", mode)
	row := read()
	var route routing.Route
	if err := json.Unmarshal(row.Route, &route); err != nil || route.Reason == "" {
		t.Fatal("missing timer result", err)
	}
	return row, route
}

func TestVoiceSleepTimerPreservesPlayback(t *testing.T) {
	d, _, q, _ := queueSetup(t)
	sp := &voiceSleepStarter{}
	d.Engine, d.Live = sp, live.New()
	d.Remember("d1", "虚构曲目", "", 1, "")
	preparing, current, done := d.begin(t.Context(), "d1")
	defer done()
	for i, query := range []string{"小爱同学，十五分钟后停止播放", "半小时后关音乐", "取消睡眠定时", "取消睡眠定时"} {
		row, route := dispatchVoiceSleep(t, d, "d1", store.ModeTakeover, query, int64(i+1), false)
		if row.Stage != store.StageNative || route.Preview {
			t.Fatalf("timer was not applied: %s %+v", row.Stage, route)
		}
		if !current() || preparing.Err() != nil || d.queued("d1") != q || !d.Follows("d1") {
			t.Fatal("timer interrupted pending playback, queue or follow-up")
		}
		if len(sp.heard) != i+1 || sp.heard[i] != (Heard{Answer: 2}) {
			t.Fatalf("timer was heard as playback control: %+v", sp.heard)
		}
	}
	want := []voiceSleepCall{{"d1", 15}, {"d1", 30}, {"d1", 0}, {"d1", 0}}
	if !slices.Equal(sp.calls, want) || sp.released != 0 || len(sp.started)+len(sp.spoken) != 0 {
		t.Fatalf("unexpected playback or timer operations: %+v", sp)
	}
}

func TestVoiceSleepTimerPermissionsAndOrdering(t *testing.T) {
	d, _, _, _ := queueSetup(t)
	sp := &voiceSleepStarter{}
	d.Engine, d.Live = sp, live.New()
	ctx := t.Context()
	now := time.Unix(1000, 0)
	if _, err := d.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1"}, {DeviceID: "peer"}}, now); err != nil {
		t.Fatal(err)
	}
	mode := func(dev, m string) {
		t.Helper()
		if _, err := d.Store.SetDeviceMode(ctx, dev, m); err != nil {
			t.Fatal(err)
		}
	}
	mode("peer", store.ModeTakeover)
	if _, err := d.Store.SaveStereoPair(ctx, store.StereoPair{
		LeadDeviceID: "d1", PeerDeviceID: "peer", PlayAPI: xiaomi.PlayAPIURL, Verified: true,
	}, now); err != nil {
		t.Fatal(err)
	}
	deny := ""
	d.Allowed = func(dev string) bool { return dev != deny }
	for i, tc := range []struct {
		dev, heardMode, blocked, observed string
		stale                             bool
	}{
		{"d1", store.ModeObserve, "", "", false},
		{"d1", store.ModeTakeover, "d1", "", false},
		{"peer", store.ModeObserve, "", "", false},
		{"peer", store.ModeTakeover, "peer", "", false},
		{"peer", store.ModeTakeover, "d1", "", false},
		{"peer", store.ModeTakeover, "", "peer", false},
		{"peer", store.ModeTakeover, "", "d1", false},
		{"peer", store.ModeTakeover, "", "", true},
	} {
		deny = tc.blocked
		if tc.observed != "" {
			mode(tc.observed, store.ModeObserve)
		}
		row, route := dispatchVoiceSleep(t, d, tc.dev, tc.heardMode, "取消睡眠定时", int64(i+1), tc.stale)
		if !route.Preview || len(sp.calls)+len(sp.heard) != 0 || tc.heardMode == store.ModeObserve && row.Stage != store.StageObserved {
			t.Fatalf("unexpected timer action for %+v: %+v", tc, sp)
		}
		if tc.observed != "" {
			mode(tc.observed, store.ModeTakeover)
		}
	}
	dispatchVoiceSleep(t, d, "peer", store.ModeTakeover, "一小时后停止播放", 10, false)
	dispatchVoiceSleep(t, d, "d1", store.ModeTakeover, "取消睡眠定时", 12, false)
	late, route := dispatchVoiceSleep(t, d, "peer", store.ModeTakeover, "15分钟后暂停", 11, false)
	if !route.Preview || late.Stage != store.StageSkipped || !slices.Equal(sp.calls, []voiceSleepCall{{"d1", 60}, {"d1", 0}}) {
		t.Fatalf("stereo relay or stale order: %+v", sp.calls)
	}
	if _, err := d.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1"}}, now.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	dispatchVoiceSleep(t, d, "peer", store.ModeTakeover, "15分钟后暂停", 13, false)
	if len(sp.calls) != 2 || len(sp.heard) != 2 {
		t.Fatal("removed peer still controlled playback")
	}
}

func TestVoiceSleepTimerFailureIsPrivate(t *testing.T) {
	d, _, _, _ := queueSetup(t)
	var log bytes.Buffer
	sp := &voiceSleepStarter{err: errors.New("synthetic failure details")}
	d.Engine, d.Live, d.Log = sp, live.New(), slog.New(slog.NewTextHandler(&log, nil))
	for i, query := range []string{"15分钟后暂停", "取消睡眠定时"} {
		row, route := dispatchVoiceSleep(t, d, "d1", store.ModeTakeover, query, int64(i+1), false)
		flow := d.Live.Flows()[i]
		if len(sp.calls) != i+1 || row.Stage != store.StageSkipped || !flow.Done || flow.Note != route.Reason {
			t.Fatalf("unexpected failure result: %s %+v", row.Stage, route)
		}
		for _, private := range []string{sp.err.Error(), query, "d1"} {
			if strings.Contains(log.String(), private) || bytes.Contains(row.Route, []byte(private)) {
				t.Error("timer result or log contains private details")
			}
		}
	}
}
