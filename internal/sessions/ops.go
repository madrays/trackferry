package sessions

import (
	"context"
	"errors"
	"slices"
	"time"

	"trackferry/internal/playlist"
)

// 能做的操作。
const (
	At     = "at"     // 设备放到了哪
	Insert = "insert" // 插到下一首或加到队尾
	Remove = "remove"
	Move   = "move"
	Swap   = "swap" // 原位换成同一首歌的另一个版本
	Mode   = "mode"
	Clear  = "clear_upcoming" // 只留正在放的这首
)

// Op 是一个操作。除了 At 都要带 Key，同一个 Key 只做一次；At 带递增的 Seq，晚到的旧位置丢掉。
// 要插、要换的歌都已经不在曲库时 Songs 是空的，什么都不改，但也算做过。
type Op struct {
	Do, Key     string
	Slot, Round int // Round 只给 At
	PositionMS  int64
	Seq         int64
	Paused      bool
	Last        bool // Insert：加到队尾，否则是下一首
	Songs       []playlist.Song
	After       int // Move：挪到哪条后面，-1 是最前
	Mode        playlist.Mode
}

// Result 是一批操作之后的样子。
type Result struct {
	State   State
	Changed bool // 设备手里的列表已经不对了，要换成下面的窗口
	Window  []playlist.Entry
	Gone    []int    // 这些条目已经不在，或已经不是这一轮
	Playing []string // 这些插入只含正在放的那首，没有动
}

// Done 是这些 key 里已经做过的，不用再为它们展开来源。
func (s *Service) Done(ctx context.Context, owner Owner, id string, keys []string) (done map[string]bool, err error) {
	done = map[string]bool{}
	err = s.with(ctx, owner, id, func(e *session) {
		for _, key := range keys {
			done[key] = slices.Contains(e.done, keyMark(key))
		}
	})
	return done, err
}

// Apply 按顺序做一批操作。每个操作都指向固定条目，所以 rev 对不上也照做：按收到的先后执行，
// 后到的生效；rev 只用来判断设备手里的列表是不是旧了。调用方要先查过参数。
func (s *Service) Apply(ctx context.Context, owner Owner, id string, rev uint64, ops []Op, before, after int) (out Result, err error) {
	err = s.with(ctx, owner, id, func(e *session) {
		was := e.state()
		for _, op := range ops {
			if op.Do == At {
				e.moveTo(s, op, &out)
				continue
			}
			mark, rev := keyMark(op.Key), e.list.Rev()
			if slices.Contains(e.done, mark) {
				continue
			}
			switch err := e.edit(op); {
			case errors.Is(err, playlist.ErrGone):
				gone := op.Slot
				if _, here := e.list.Around(op.Slot, 0, 0); here { // 不在的是要挪到它后面的那条
					gone = op.After
				}
				out.Gone = append(out.Gone, gone)
			case errors.Is(err, playlist.ErrPlaying):
				out.Playing = append(out.Playing, op.Key)
			case err != nil:
				s.log.Warn("播放列表　有一个操作没做成", "操作", op.Do, "原因", err)
			}
			if op.Do != Mode && e.list.Rev() != rev { // 用户动过手，以后不再按来源展开，免得把他的改动冲掉
				e.origin.Source, e.origin.Follow = nil, false
			}
			e.done = append(e.done, mark)
			if over := len(e.done) - keepDone; over > 0 {
				e.done = slices.Delete(e.done, 0, over)
			}
			e.listNew = true
		}
		e.used = time.Now()
		out.State = e.state()
		// 随机进了下一轮，顺序也换了。
		e.listNew = e.listNew || out.State.Current.Round != was.Current.Round
		if e.listNew {
			s.later(e, listDelay)
		}
		out.Changed = was.Rev != rev || out.State.Rev != was.Rev || len(out.Gone) > 0
		out.Window, _ = e.list.Around(out.State.Current.Slot, before, after)
	})
	return out, err
}

func (e *session) moveTo(s *Service, op Op, out *Result) {
	if op.Seq <= e.seq {
		return
	}
	e.seq, e.posNew = op.Seq, true // 收到过的序号都要存下，重启后才认得出晚到的
	was, _ := e.list.Current()
	if e.list.Select(op.Slot, op.Round) != nil {
		out.Gone = append(out.Gone, op.Slot)
		s.later(e, turnDelay)
		return
	}
	e.position, e.step = op.PositionMS, playlist.Keep
	if op.Paused || was.Slot != op.Slot || was.Round != op.Round {
		s.later(e, turnDelay)
	} else {
		s.later(e, tickEvery-time.Since(e.saved))
	}
}

func (e *session) edit(op Op) error {
	switch op.Do {
	case Insert:
		if op.Last {
			return e.list.Append(op.Songs...)
		}
		return e.list.PlayNext(op.Songs...)
	case Remove:
		step, err := e.list.Remove(op.Slot)
		if step != playlist.Keep { // 删的是正在放的那首
			e.position = 0
			if e.step != playlist.Stop { // 已经停下的，再删也不自己响起来
				e.step = step
			}
		}
		return err
	case Move:
		return e.list.Move(op.Slot, op.After)
	case Swap:
		if len(op.Songs) == 0 {
			return nil
		}
		return e.list.Swap(op.Slot, op.Songs[0])
	case Mode:
		return e.list.SetMode(op.Mode)
	case Clear:
		e.list.ClearUpcoming()
	}
	return nil
}
