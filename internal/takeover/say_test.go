package takeover

import (
	"context"
	"errors"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
)

type slowSpeech struct{ Speaker }

func (slowSpeech) SpeakTo(ctx context.Context, _, _, _, _ string) (string, error) {
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case <-time.After(18 * time.Second):
		return "原接口", nil
	}
}

func TestVoiceFeedbackDoesNotWaitForHASpeechTimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		e, sp, st := setup(t)
		ctx := t.Context()
		if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1"}}, time.Now()); err != nil {
			t.Fatal(err)
		}
		e.sp = prompt{slowSpeech{sp}}
		start := time.Now()
		if err := e.Say(ctx, "d1", func() string { return "已收藏" }); !errors.Is(err, context.DeadlineExceeded) || time.Since(start) != 8*time.Second {
			t.Fatalf("feedback took %v, err %v", time.Since(start), err)
		}
		if err := e.SayText(ctx, "d1", "试音"); err != nil {
			t.Fatal(err)
		}
	})
}
