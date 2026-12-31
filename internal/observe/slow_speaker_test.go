package observe

import (
	"context"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/takeover"
	"trackferry/internal/xiaomi"
)

type slowPauseSpeaker struct {
	takeover.Speaker
	once    sync.Once
	reading chan struct{}
	ready   time.Time
}

func (s *slowPauseSpeaker) PlayStatus(context.Context, string) (xiaomi.PlayStatus, error) {
	s.once.Do(func() {
		s.ready = time.Now().Add(10 * time.Second)
		close(s.reading)
	})
	// Both probes wait outside Once so virtual time can advance.
	time.Sleep(time.Until(s.ready))
	return xiaomi.PlayStatus{Status: xiaomi.PlayPaused}, nil
}

func (*slowPauseSpeaker) PlayerOp(context.Context, string, string) error { return nil }

func TestSlowPauseDoesNotBlockOtherSpeaker(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		o, src, st, clock := setup(t)
		ctx := t.Context()
		for _, id := range []string{"d1", "d2"} {
			if _, err := st.SetDeviceMode(ctx, id, store.ModeTakeover); err != nil {
				t.Fatal(err)
			}
		}
		tick(o, clock, 0)
		sp := &slowPauseSpeaker{reading: make(chan struct{})}
		e := takeover.New(sp, st, o.log, takeover.DefaultTiming)
		d := &takeover.Dispatcher{Engine: e, Store: st}
		o.OnOther = func(id string, r xiaomi.Record) {
			d.OnOther(ctx, id, r.Time, takeover.Heard{Answer: 1})
		}
		heard := make(chan store.Command, 1)
		o.OnCommand(func(_ context.Context, c store.Command, _, _ string) { heard <- c })
		paused := make(chan error, 1)
		go func() { paused <- e.Press(ctx, "d1", takeover.ControlPause) }()
		<-sp.reading
		start := time.Now()
		poll := func(id, query string) {
			src.set([]xiaomi.Record{{Time: clock.UnixMilli(), Query: query}}, nil)
			o.wg.Add(1)
			o.poll(ctx, id, o.watches[id], false)
		}
		poll("d1", "今天天气怎么样")
		poll("d2", "播放晴天")
		o.wg.Wait()
		// A slow button must not prevent a new operation on A either.
		if err := e.WhileIdle("d1", func() error { return nil }); err != nil {
			t.Fatal(err)
		}
		select {
		case c := <-heard:
			if c.DeviceID != "d2" || c.IntentTitle != "晴天" || time.Since(start) != 0 {
				t.Fatalf("command on %s after %v: %+v", c.DeviceID, time.Since(start), c)
			}
		default:
			t.Fatal("second speaker's request missing")
		}
		if err := <-paused; err != nil {
			t.Fatal(err)
		}
	})
}

func TestSlowDismissDoesNotBlockOtherSpeaker(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		o, src, st, clock := setup(t)
		if _, err := st.SetDeviceMode(t.Context(), "d2", store.ModeTakeover); err != nil {
			t.Fatal(err)
		}
		tick(o, clock, 0)
		dismissing := make(chan struct{})
		o.OnOther = func(string, xiaomi.Record) {
			close(dismissing)
			time.Sleep(10 * time.Second)
		}
		heard := make(chan store.Command, 1)
		o.OnCommand(func(_ context.Context, c store.Command, _, _ string) { heard <- c })
		src.set([]xiaomi.Record{{Time: clock.UnixMilli(), Query: "闹钟别响了"}}, nil)
		o.wg.Add(1)
		go o.poll(t.Context(), "d1", o.watches["d1"], false)
		<-dismissing
		start := time.Now()
		src.set([]xiaomi.Record{{Time: clock.UnixMilli(), Query: "播放晴天"}}, nil)
		o.wg.Add(1)
		o.poll(t.Context(), "d2", o.watches["d2"], false)
		if c := <-heard; c.DeviceID != "d2" || time.Since(start) != 0 {
			t.Fatalf("command on %s after %v", c.DeviceID, time.Since(start))
		}
		o.wg.Wait()
	})
}
