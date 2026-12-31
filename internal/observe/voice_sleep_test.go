package observe

import (
	"bytes"
	"context"
	"log/slog"
	"testing"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

func TestVoiceSleepTimerWatermarkAndDuplicates(t *testing.T) {
	o, src, st, clock := setup(t)
	base := clock.UnixMilli()
	src.set([]xiaomi.Record{{RequestID: "baseline", Time: base, Query: "取消睡眠定时"}}, nil)
	tick(o, clock, 0)

	var log bytes.Buffer
	o.log = slog.New(slog.NewTextHandler(&log, nil))
	o.OnOther = func(string, xiaomi.Record) { t.Error("timer reached OnOther") }
	commands := make(chan store.Command, 8)
	o.OnCommand(func(_ context.Context, c store.Command, _, mode string) {
		if mode != store.ModeObserve {
			t.Errorf("mode=%s", mode)
		}
		commands <- c
	})
	for _, r := range []xiaomi.Record{
		{RequestID: "baseline", Time: base, Query: "取消睡眠定时"},
		{RequestID: "late", Time: base + 1, Query: "半小时后关音乐"},
		{RequestID: "set", Time: base + 181000, Query: "小爱同学，十五分钟后停止播放"},
		{RequestID: "set", Time: base + 182000, Query: "小爱同学，十五分钟后停止播放"},
		{Time: base + 183000, Query: "取消睡眠定时"},
		{Time: base + 183000, Query: "取消睡眠定时"},
	} {
		src.set([]xiaomi.Record{r}, nil)
		if r.RequestID == "late" {
			tick(o, clock, 3*time.Minute)
		} else {
			tick(o, clock, time.Second)
		}
	}
	close(commands)
	rows, err := st.Commands(t.Context(), "d1", 0, 10)
	if err != nil || len(rows) != 3 || len(commands) != len(rows) {
		t.Fatalf("rows=%d callbacks=%d err=%v", len(rows), len(commands), err)
	}
	for i := len(rows) - 1; i >= 0; i-- {
		c := <-commands
		if c.ID != rows[i].ID || c.Query != rows[i].Query || c.Stale != (i == 2) ||
			c.IntentKind != intent.KindControl || c.IntentControl != intent.ControlSleepTimer || c.Stage != store.StageObserved {
			t.Errorf("unexpected observed command: %+v", c)
		}
		if bytes.Contains(log.Bytes(), []byte(c.Query)) || bytes.Contains(log.Bytes(), []byte("书房")) {
			t.Error("timer log contains the utterance or device name")
		}
	}
}
