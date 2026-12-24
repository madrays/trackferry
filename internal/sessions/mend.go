package sessions

import (
	"context"

	"trackferry/internal/playlist"
)

// Mend 在曲库变过之后核对一份会话：当前这首换了编号就按记下的路径找回；一半以上的歌不在了，
// 就用 again 按来源重新展开，从当前这首接着放。每一版曲库只核对一次。
//
// again 可能要等外面的服务器，所以不占着会话；等的时候列表被改过就不换，留给下一版。
// 展开出来的还不如现在剩的多（比如服务器连不上），也不换。
func (s *Service) Mend(ctx context.Context, owner Owner, id string, again func(Origin) (listed, auto []playlist.Song)) error {
	if s.lib == nil {
		return s.with(ctx, owner, id, func(*session) {})
	}
	var from Origin
	var rev uint64
	left, half := 0, false
	if err := s.with(ctx, owner, id, func(e *session) {
		view := s.lib.Snapshot()
		if e.checked == view.Version() {
			return
		}
		e.checked = view.Version()
		has := func(id int64) bool { _, ok := view.Track(id); return ok }
		if now, _ := e.list.Current(); now.Song.ID > 0 && now.Song.ID == e.pathOf && !has(now.Song.ID) {
			if t, ok := s.lib.ByListPath(e.path); ok && e.list.Swap(now.Slot, playlist.Song{ID: t.ID}) == nil {
				e.listNew = true
				s.later(e, listDelay)
			}
		}
		gone, total := e.list.Missing(has)
		from, rev, left, half = e.origin, e.list.Rev(), total-gone, 2*gone > total
	}); err != nil || !half {
		return err
	}
	listed, auto := again(from)
	if len(listed)+len(auto) <= left {
		return nil
	}
	return s.with(ctx, owner, id, func(e *session) {
		if e.list.Rev() != rev {
			return
		}
		if err := e.list.Renew(listed, auto); err != nil {
			s.log.Warn("播放列表　没能按来源重新展开", "原因", err)
			return
		}
		e.listNew = true
		s.later(e, listDelay)
	})
}
