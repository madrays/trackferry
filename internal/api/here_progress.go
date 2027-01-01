package api

import (
	"net/http"
	"strconv"
	"time"

	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

// 取流与进度必须来自同一次登录或同一台配对电视。固定令牌没有自己的播放器。
func playbackOwner(r *http.Request) store.PlayOwner {
	if id, _ := r.Context().Value(tvDeviceKey{}).(string); id != "" {
		return store.PlayOwner{Device: "tv:" + id}
	}
	p, _ := principalFromContext(r.Context())
	if p.Kind == PrincipalUser {
		if p.DeviceID != "" {
			return store.AppOwner(p.UserID, p.DeviceID)
		}
		if p.SessionToken != "" {
			return store.WebOwner(p.UserID, p.SessionToken)
		}
	}
	return store.PlayOwner{}
}

type localSong struct {
	owner store.PlayOwner
	key   string // 队列中的键，实际放的可能是另一来源的版本
}

type localStream struct {
	rt   *routing.Route
	open stream.Opener
	at   time.Time
}

type localPlay struct {
	key, entry    string
	rt            *routing.Route
	at            time.Time
	position      int64
	played        time.Duration
	playing, done bool
}

func (h *here) clock() time.Time {
	if h.now != nil {
		return h.now()
	}
	return time.Now()
}

func (h *here) continueStream(song localSong, rt *routing.Route) stream.Opener {
	h.mu.Lock()
	defer h.mu.Unlock()
	if prior := h.streams[song]; prior.rt == rt {
		return prior.open
	}
	return nil
}

func (h *here) loaded(song localSong, rt *routing.Route, open stream.Opener, preload bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.clock()
	for k, x := range h.streams {
		if now.Sub(x.at) > heardFor {
			delete(h.streams, k)
		}
	}
	for k, x := range h.plays {
		if now.Sub(x.at) > heardFor {
			delete(h.plays, k)
		}
	}
	if h.streams == nil {
		h.streams = make(map[localSong]localStream)
		h.plays = make(map[store.PlayOwner]*localPlay)
	}
	// 预取的原版可以随后由本机直接播放，不能拿它替换正在放的代播版本。
	if preload {
		if p := h.plays[song.owner]; p != nil && p.key == song.key && p.playing {
			return
		}
	}
	h.streams[song] = localStream{rt, open, now}
}

// 只累计相邻两次报告之间实际走过的时间。首次位置可能是断点，进度条跳跃、
// 暂停、断线补报都不补计。旧网页最长每 15 秒报一次，留一点网络余量。
func (p *localPlay) advance(now time.Time, position int64, playing bool) bool {
	elapsed, moved := now.Sub(p.at), position-p.position
	if p.playing && playing && elapsed > 0 && elapsed <= 20*time.Second &&
		moved > 0 && moved <= elapsed.Milliseconds()+1000 {
		p.played += min(elapsed, time.Duration(moved)*time.Millisecond)
	}
	p.at, p.position, p.playing = now, position, playing
	if p.done || p.played < takeover.KeepAfter {
		return false
	}
	p.done = true
	return true
}

// localProgress 不解析歌名、不查平台，也不等待下载。返回 true 表示本次播放不用再专门报进度。
func (s *Server) localProgress(owner store.PlayOwner, key, entry string, ms int64, playing bool) bool {
	if owner.Device == "" || s.Dispatcher == nil || s.Dispatcher.Keep == nil {
		return true
	}
	h := &s.here
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.clock()
	p := h.plays[owner]
	// 旧原生端只有部分歌单或播放会话上报位置。新版的播放器另报播放编号，
	// 同一设备的歌单存档不能重置它，也不能让一段时间算两遍。
	if entry == "" && p != nil && p.entry != "" && p.key == key {
		return p.done
	}
	x, ok := h.streams[localSong{owner, key}]
	if !ok || now.Sub(x.at) > heardFor {
		delete(h.plays, owner)
		return false
	}
	if p == nil || p.key != key || p.entry != entry || p.rt != x.rt {
		p = &localPlay{key: key, entry: entry, rt: x.rt}
		h.plays[owner] = p
	}
	if p.advance(now, ms, playing) {
		go s.Dispatcher.Keep(p.rt)
	}
	return p.done
}

// 手机和 Windows 单独点歌时没有服务端歌单或播放会话。
func (s *Server) clientOnlineProgress(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Online   string `json:"online"`
		Play     int64  `json:"play"`
		Position *int64 `json:"position_ms"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	if req.Online == "" || len(req.Online) > maxOnlineKey || req.Play < 1 ||
		req.Position == nil || *req.Position < 0 || *req.Position > maxPositionMS {
		writeError(w, 400, "bad_progress", "播放进度无效")
		return
	}
	done := s.localProgress(playbackOwner(r), req.Online, strconv.FormatInt(req.Play, 10), *req.Position, true)
	writeJSON(w, 200, map[string]bool{"done": done})
}
