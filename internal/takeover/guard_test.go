package takeover

import (
	"context"
	"log/slog"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/store/storetest"
	"trackferry/internal/xiaomi"
)

// Reports playing even before accepting a stream. The first reading belongs
// to the previous song, subsequent readings repeat the last supplied position.
type stalePlayingSpeaker struct {
	*apiSwitchSpeaker
	positions []int64
	pushes    []time.Time
}

func (s *stalePlayingSpeaker) PlayStatus(context.Context, string) (xiaomi.PlayStatus, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := xiaomi.PlayStatus{Status: xiaomi.PlayPlaying, Volume: 40, Position: 13538, Duration: 258995}
	if len(s.calls) > 0 {
		p.Position, p.Duration = s.positions[0], 0
		if len(s.positions) > 1 {
			s.positions = s.positions[1:]
		}
	}
	return p, nil
}

func (s *stalePlayingSpeaker) PlayURLWithAPI(ctx context.Context, dev, api, url, id string) error {
	s.pushes = append(s.pushes, time.Now())
	return s.apiSwitchSpeaker.PlayURLWithAPI(ctx, dev, api, url, id)
}

func TestGuardPlayingWithoutFetch(t *testing.T) {
	const home = "http://nas/stream/test.wav"
	const away = "https://away.example.com/stream/test.wav"
	for _, tc := range []struct {
		name                                string
		positions                           []int64
		accept                              string
		dual, direct, wma, slow, duringPrep bool
		want                                []string
	}{
		{name: "zero", positions: []int64{0}, accept: "url", want: []string{"music:" + home, "url:" + home}},
		{name: "missing", positions: []int64{-1}, dual: true, accept: "url", want: []string{"music:" + home, "music:" + away, "url:" + home}},
		{name: "old position then zero", positions: []int64{14000, 0, -1, 0}, accept: "url", want: []string{"music:" + home, "url:" + home}},
		{name: "fetched", positions: []int64{0}, accept: "music"},
		{name: "advanced then missing", positions: []int64{0, 350, -1}},
		{name: "external direct", positions: []int64{0}, direct: true},
		{name: "slow fetch", positions: []int64{-1}, slow: true},
		{name: "fetch during conversion", positions: []int64{0}, dual: true, duringPrep: true},
		{name: "WMA", positions: []int64{0}, dual: true, wma: true},
		{name: "no fetch", positions: []int64{-1}, want: []string{"music:" + home, "url:" + home, "url:" + home}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				sp := &stalePlayingSpeaker{apiSwitchSpeaker: &apiSwitchSpeaker{acceptAPI: tc.accept, fetched: make(chan struct{})}, positions: tc.positions}
				st := storetest.Open(t, t.TempDir())
				tm := DefaultTiming
				tm.MaxWatch = time.Second
				e := New(sp, st, slog.New(slog.DiscardHandler), tm)
				e.checks = nil
				tr := Track{URL: home, Fetched: sp.fetched, WMA: tc.wma}
				if tc.dual {
					tr.Route, tr.AltRoute, tr.AltURL = store.RouteHome, store.RouteAway, away
				}
				if tc.direct {
					tr.URL, tr.Fetched = "https://external.example.com/song.mp3", nil
				}
				if tc.slow {
					time.AfterFunc(tm.Settle+tm.Guard*3/8-time.Millisecond, func() { close(sp.fetched) })
				}
				if tc.duringPrep {
					tr.AltPrepare = func(context.Context) (Track, bool) {
						close(sp.fetched)
						return Track{URL: away, Fetched: make(chan struct{})}, true
					}
				}
				run, err := e.Run(t.Context(), Request{DeviceID: "speaker", Hardware: "L15A", Kind: "test", Track: tr})
				if err != nil {
					t.Fatal(err)
				}
				want := tc.want
				if want == nil {
					want = []string{"music:" + tr.URL}
				}
				if !slices.Equal(sp.calls, want) {
					t.Fatalf("calls %v, want %v", sp.calls, want)
				}
				for i := 1; i < len(sp.pushes); i++ {
					if sp.pushes[i].Sub(sp.pushes[i-1]) < tm.Guard*3/8 {
						t.Fatal("early retry", sp.pushes)
					}
				}
				if tc.accept != "" || tc.slow || tc.duringPrep {
					if run.Outcome != store.OutcomeConfirmed {
						t.Fatal(run.Outcome, steps(run))
					}
				} else if len(want) > 1 {
					d := run.Diagnosis
					if d == nil || d.Code != "A02" || !slices.ContainsFunc(d.Timeline, func(line string) bool {
						return strings.Contains(line, "进度") && strings.Contains(line, "player_play_url") && !strings.Contains(line, home)
					}) {
						t.Fatal(d)
					}
				}
			})
		})
	}
}
