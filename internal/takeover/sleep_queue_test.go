package takeover

import (
	"errors"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

// Let the writer finish before the next run waits for its mutex. A
// blocked mutex prevents synctest from advancing the writer's clock.
func finishSleepRun(e *Engine, id string) {
	dev := e.device(id)
	if dev.runDone != nil {
		e.CancelRun(id, dev.runID)
		<-dev.runDone
	}
}

// Leave a confirmed song on the speaker with one second until sleep.
func sleepQueuePlaying(t *testing.T) (*Dispatcher, *queue, *sleepSpeaker) {
	t.Helper()
	d, _, q, _ := queueSetup(t)
	q.order = slices.Clone(q.ids)
	sp := &sleepSpeaker{fakeSpeaker: newSpeaker()}
	e := New(sp, d.Store, d.Log, DefaultTiming)
	e.checks = nil // volume retry timers are outside this queue and sleep-timer test
	d.Engine = e
	ctx := t.Context()
	if err := e.StartSleepTimers(ctx, d, nil); err != nil {
		t.Fatal(err)
	}
	r := req(sp.fakeSpeaker)
	r.Kind, r.Track.Length, r.Ended = "push", time.Hour, d.turn(q)
	if _, err := e.Start(ctx, r); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { finishSleepRun(e, q.dev) })
	d.Remember(q.dev, "原曲", "歌手", 1, "")
	time.Sleep(10 * time.Second)
	if err := d.SetVoiceSleepTimer(ctx, q.dev, 1); err != nil {
		t.Fatal(err)
	}
	time.Sleep(59 * time.Second)
	return d, q, sp
}

func TestSleepTimerDuringSkip(t *testing.T) {
	for _, action := range []string{"next", "remove", "voice", "inserted", "wish"} {
		t.Run(action, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, q, sp := sleepQueuePlaying(t)
				ctx := t.Context()
				want := int64(2)
				switch action {
				case "inserted":
					want = 8
					if !d.QueueTrack(q.dev, want, true) {
						t.Fatal("missing queue")
					}
				case "wish":
					want = 1
					if ok, err := d.Want(q.dev, wishOf("插播", nil)); !ok || err != nil {
						t.Fatal(err)
					}
				}
				open := d.Open
				d.Open = func(rt *routing.Route, p online.Player) stream.Opener {
					time.Sleep(6 * time.Second)
					return open(rt, p)
				}
				var err error
				switch action {
				case "voice":
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: time.Now().UnixMilli()}, q.hardware, store.ModeTakeover)
				case "remove":
					err = d.RemoveCurrent(ctx, q.dev)
				default:
					err = d.Skip(ctx, q.dev, 1)
				}
				if action != "voice" && !errors.Is(err, store.ErrSleepConflict) {
					t.Fatal(err)
				}
				if status, _ := sp.PlayStatus(ctx, q.dev); status.Status != xiaomi.PlayPaused || len(sp.urls()) != 1 {
					t.Fatalf("status=%d pushes=%d", status.Status, len(sp.urls()))
				}
				if d.queued(q.dev) != q || q.ids[q.pos] != want || q.ids[0] != 1 {
					t.Fatalf("queue after sleep: %v at %d", q.ids, q.pos)
				}
			})
		})
	}
}

func TestSleepTimerLatePlaybackLeavesNewQueue(t *testing.T) {
	for _, kind := range []string{"ask", "link", "voice skip", "voice song", "skip"} {
		t.Run(kind, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, q, sp := sleepQueuePlaying(t)
				ctx := t.Context()
				dev, err := d.Store.Device(ctx, q.dev)
				if err != nil {
					t.Fatal(err)
				}
				d.Router = &fakeDecider{found: true}
				var fresh *queue
				replace := func() {
					time.Sleep(6 * time.Second)
					fresh = &queue{dev: q.dev, ids: []int64{8, 9}, list: "新列表"}
					d.follow(fresh)
					d.Remember(q.dev, "新曲", "歌手", 8, "")
				}
				switch kind {
				case "ask", "skip":
					d.Open = func(*routing.Route, online.Player) stream.Opener { replace(); return nil }
					if kind == "ask" {
						_, err = d.Ask(ctx, dev, "播放晚潮")
					} else {
						err = d.Skip(ctx, q.dev, 1)
					}
				case "link":
					old := PlaybackRequest(ctx)
					replace()
					h, e := d.Streams.Proxy(nil, "电台", time.Hour)
					if e != nil {
						t.Fatal(e)
					}
					_, err = d.PlayLink(old, dev, "电台", h)
				case "voice song":
					heard := time.Now().UnixMilli()
					replace()
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "播放晚潮", IntentKind: intent.KindSong, IntentTitle: "晚潮", UpstreamMS: heard}, q.hardware, store.ModeTakeover)
				case "voice skip":
					heard := time.Now().UnixMilli()
					replace()
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: heard}, q.hardware, store.ModeTakeover)
				}
				if kind != "voice skip" && kind != "voice song" && !errors.Is(err, store.ErrSleepConflict) {
					t.Fatal(err)
				}
				if last, ok := d.previous(q.dev); !ok || last.Track != 8 || fresh == nil || d.queued(q.dev) != fresh || fresh.pos != 0 || len(sp.urls()) != 1 {
					t.Fatalf("late request changed playback: %+v queue=%+v", last, d.Queue(q.dev))
				}
				finishSleepRun(d.Engine.(*Engine), q.dev)
				if kind == "voice skip" {
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: time.Now().UnixMilli()}, q.hardware, store.ModeTakeover)
					if fresh.pos != 1 || d.queued(q.dev) != fresh {
						t.Fatal("fresh voice skip failed", d.Queue(q.dev))
					}
				}
				if kind == "ask" {
					d.Open = func(*routing.Route, online.Player) stream.Opener { return nil }
					if _, err := d.Ask(ctx, dev, "播放晚潮"); err != nil || d.queued(q.dev) == fresh {
						t.Fatal("fresh request refused", err)
					}
				}
			})
		})
	}
}

func TestSleepTimerVoiceStopUsesRecognitionTime(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, q, sp := sleepQueuePlaying(t)
		e := d.Engine.(*Engine)
		ctx := t.Context()
		old := time.Now().UnixMilli()
		time.Sleep(6 * time.Second)
		finishSleepRun(e, q.dev)
		r := resumableSleepSong(sp.fakeSpeaker, time.Hour)
		r.Ended = d.After(q.dev, q.hardware, 8, nil, true)
		run, err := e.Start(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		time.Sleep(10 * time.Second)
		stop := func(at int64) {
			d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "别唱了", IntentKind: intent.KindControl, IntentControl: "stop", UpstreamMS: at}, q.hardware, store.ModeTakeover)
			time.Sleep(3 * time.Second)
		}
		d.Remember(q.dev, "新曲", "歌手", 8, "")
		d.OnOther(ctx, q.dev, old, Heard{Audio: true})
		if last, ok := d.previous(q.dev); !ok || last.Track != 8 {
			t.Fatal("late native audio displaced new song")
		}
		stop(old)
		if !e.IsRun(q.dev, run.ID) || d.Queue(q.dev) == nil {
			t.Fatal("late stop cleared new song")
		}
		stop(time.Now().UnixMilli())
		if e.Playing(q.dev) || d.Queue(q.dev) != nil {
			t.Fatal("fresh stop ignored")
		}
	})
}
