package tv

import (
	"errors"
	"testing"
	"time"
)

func TestRemoteOnlyExposesLivePlaybackAndRequiresAcknowledgment(t *testing.T) {
	m := NewRemote()
	now := time.Now()
	m.now = func() time.Time { return now }
	h := Heartbeat{Epoch: "boot", Sequence: 1, Playback: Playback{Entry: "b", Revision: "list", Index: 1, Count: 2, Phase: "paused", Queue: []Ref{{ID: 1}, {ID: 2}}}}
	if _, err := m.Submit("tv", Command{Action: "play"}); !errors.Is(err, ErrOffline) {
		t.Fatal(err)
	}
	m.Sync("tv", h)
	if _, err := m.Submit("tv", Command{Action: "seek", Entry: "stale"}); !errors.Is(err, ErrMoved) {
		t.Fatal(err)
	}
	cmd, err := m.Submit("tv", Command{Action: "play", Entry: "b"})
	if err != nil {
		t.Fatal(err)
	}
	h.Sequence++
	h.Playback.Queue = nil
	if got := m.Sync("tv", h); got.Command == nil || got.Command.ID != cmd.ID || got.NeedQueue {
		t.Fatal(got)
	}
	if p, online := m.State("tv", true); !online || p.Queue[1].ID != 2 {
		t.Fatal(p, online)
	}
	if got := m.Status("tv", cmd.ID); got.State != "pending" {
		t.Fatal(got)
	}
	h.Result = &Result{ID: cmd.ID, State: "done"}
	m.Sync("tv", h) // duplicate sequence cannot acknowledge a command
	if got := m.Status("tv", cmd.ID); got.State != "pending" {
		t.Fatal(got)
	}
	h.Sequence++
	h.Playback.Phase = "playing"
	if got := m.Sync("tv", h); !got.ResultAccepted {
		t.Fatal("TV must know its confirmation was accepted", got)
	}
	next, err := m.Submit("tv", Command{Action: "pause"})
	if err != nil {
		t.Fatal(err)
	}
	m.Cancel("tv", next.ID)
	if got := m.Status("tv", cmd.ID); got.State != "done" {
		t.Fatal(got)
	}
	if got := m.Sync("tv", h); !got.ResultAccepted {
		t.Fatal("repeated confirmation should survive another command", got)
	}
	now = now.Add(OnlineFor + time.Millisecond)
	if _, online := m.State("tv", false); online {
		t.Fatal("offline TV is still available")
	}
}

func TestRemoteExpiryReconnectAndCancellation(t *testing.T) {
	m := NewRemote()
	now := time.Now()
	m.now = func() time.Time { return now }
	h := Heartbeat{Epoch: "old", Sequence: 1}
	m.Sync("tv", h)
	a, _ := m.Submit("tv", Command{Action: "load"})
	b, _ := m.Submit("tv", Command{Action: "load"})
	if got := m.Status("tv", a.ID); got.State != "superseded" {
		t.Fatal(got)
	}
	m.Cancel("tv", a.ID)
	if got := m.Status("tv", b.ID); got.State != "pending" {
		t.Fatal(got)
	}
	now = now.Add(CommandFor + 1)
	h.Sequence++
	h.Result = &Result{ID: b.ID, State: "done"}
	if got := m.Sync("tv", h); got.Command != nil || got.ResultAccepted {
		t.Fatal(got)
	}
	if got := m.Status("tv", b.ID); got.State != "failed" {
		t.Fatal(got)
	}
	c, _ := m.Submit("tv", Command{Action: "play"})
	m.Sync("tv", Heartbeat{Epoch: "new", Sequence: 1})
	h.Sequence++
	h.Result = &Result{ID: c.ID, State: "done"}
	m.Sync("tv", h)
	if got := m.Status("tv", c.ID); got.State != "failed" {
		t.Fatal(got)
	}
}

func TestLoadReceiptRetryDoesNotBindTheCurrentEntry(t *testing.T) {
	for _, which := range []string{"retry", "lost-reply", "same-entry", "new-load", "reconnected"} {
		t.Run(which, func(t *testing.T) {
			m := NewRemote()
			h := Heartbeat{Epoch: "tv", Sequence: 1}
			m.Sync("tv", h)
			load, err := m.Submit("tv", Command{Action: "load", Items: []Ref{{ID: 1}}})
			if err != nil {
				t.Fatal(err)
			}
			h.Sequence++
			h.Playback = Playback{Revision: "r", Entry: "nas/1/old", Current: Ref{ID: 1}, Phase: "playing", Count: 1}
			h.Result = &Result{ID: load.ID, State: "done"}
			lost := h
			if which == "lost-reply" {
				m.Sync("tv", h)
			}
			// 首次上报未到或仅回包丢失。同一首歌也可以重新点，不能按曲目编号推断。
			h.Sequence++
			if which != "same-entry" {
				h.Playback.Entry = "nas/1/new"
			}
			if !m.Sync("tv", h).ResultAccepted || m.Status("tv", load.ID).State != "done" {
				t.Fatal("已确认的播放结果丢失")
			}
			m.Sync("tv", lost)
			if which == "new-load" {
				if _, err := m.Submit("tv", Command{Action: "load", Items: []Ref{{ID: 2}}}); err != nil {
					t.Fatal(err)
				}
			}
			if which == "reconnected" {
				h.Epoch = "new"
				h.Sequence = 1
				h.Result = nil
				m.Sync("tv", h)
				m.Sync("tv", lost)
			}
			_, err = m.Submit("tv", Command{Action: "pause", UndoLoad: load.ID})
			if which == "new-load" {
				if !errors.Is(err, ErrMoved) {
					t.Fatal("撤回覆盖了后来下发的加载")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			h.Sequence++
			undo := m.Sync("tv", h).Command
			// 只传原加载编号。旧电视按 entry 原样匹配，既不能停 A 也不能停 B。
			if undo == nil || undo.Entry != "load:"+load.ID || undo.Entry == h.Playback.Entry || undo.Revision != "" {
				t.Fatalf("撤回错误绑定到当前条目：%+v", undo)
			}
		})
	}
}
