package api

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"trackferry/internal/cast"
	"trackferry/internal/library"
	"trackferry/internal/listrules"
	"trackferry/internal/store"
	"trackferry/internal/tv"
)

type tvDeviceKey struct{}

// 曲库歌只传编号。在线条目还有平台键、歌名和歌手，按每首最多约 1.5 KiB
// 给队列接口留空间。普通命令和音箱接力仍限 2 MiB。
const tvQueueBody = 32 << 20

func tvJSON(w http.ResponseWriter, r *http.Request, v any, refs *tv.Refs) bool {
	limit := int64(2 << 20)
	if refs != nil {
		limit = tvQueueBody
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, limit))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil || refs != nil && (len(*refs) > tv.MaxQueue || dec.InputOffset() > (2<<20)+int64(len(*refs))*1536) {
		writeError(w, 400, "bad_json", "电视播放数据无效或过大")
		return false
	}
	return true
}

func (s *Server) tvSync(w http.ResponseWriter, r *http.Request) {
	id, _ := r.Context().Value(tvDeviceKey{}).(string)
	var h tv.Heartbeat
	if !tvJSON(w, r, &h, &h.Playback.Queue) {
		return
	}
	p := h.Playback
	if len(h.Epoch) == 0 || len(h.Epoch) > 80 || h.Sequence < 1 || len(p.Revision) > 80 || len(p.Entry) > maxOnlineKey+64 || len(p.List) > 300 || len(p.PlaylistID) > 512 ||
		p.Position < 0 || p.Duration < 0 || p.Count < 0 || p.Count > tv.MaxQueue || p.Index < 0 || (p.Count > 0 && p.Index >= p.Count) ||
		(p.Queue != nil && len(p.Queue) != p.Count) || !slices.Contains([]string{"idle", "paused", "buffering", "playing", "ended", "error"}, p.Phase) ||
		!validTVRefs(p.Queue) || !validTVRefs([]tv.Ref{p.Current}) ||
		(h.Result != nil && (h.Result.Diagnosis != nil || len(h.Result.ID) > 30 || len(h.Result.Message) > 400 || !slices.Contains([]string{"done", "failed"}, h.Result.State))) {
		writeError(w, 400, "bad_report", "电视播放状态无效")
		return
	}
	update := s.Remote.Sync(id, h)
	if update.PlaybackNew {
		s.localProgress(playbackOwner(r), p.Current.Online, h.Epoch+":"+p.Entry, p.Position, p.Phase == "playing")
	}
	if update.PlaybackNew && s.Lists != nil && p.PlaylistID != "" && p.SessionMS > 0 && (p.Phase == "playing" || p.Phase == "paused" || p.Phase == "ended") {
		s.recordTVProgress(r.Context(), p)
	}
	if update.ResultNew {
		s.Log.Info("电视　操作回报", "指令", h.Result.ID, "结果", h.Result.State, "播放", p.Phase, "队列长度", p.Count)
	}
	writeJSON(w, 200, update)
}

func (s *Server) recordTVProgress(ctx context.Context, p tv.Playback) {
	_ = s.Lists.RecordPlaylistProgress(ctx, p.PlaylistID, store.PlaylistProgress{
		TrackID: p.Current.ID, Online: p.Current.Online, Position: p.Position, Finished: p.Phase == "ended", SessionMS: p.SessionMS, SampleMS: time.Now().UnixMilli(),
	})
}

func validTVRefs(refs []tv.Ref) bool {
	for _, x := range refs {
		if x.ID < 0 || len(x.Online) > maxOnlineKey || len(x.Title) > 400 || len(x.Artist) > 400 {
			return false
		}
	}
	return true
}

type tvOutput struct {
	store.TVDevice
	Kind     string      `json:"kind,omitempty"` // dlna | chromecast; "" for a TrackFerry TV
	Online   bool        `json:"online"`
	Playback tv.Playback `json:"playback"`
}

func (s *Server) tvOutputs(w http.ResponseWriter, r *http.Request) {
	var devs []store.TVDevice
	var prompt *tv.PairPrompt
	if s.TV != nil {
		var err error
		if devs, err = s.Store.TVs(r.Context()); err != nil {
			tvError(w, err)
			return
		}
		prompt = s.TV.Prompt()
	}
	out := make([]tvOutput, 0, len(devs))
	for _, d := range devs {
		p, online := s.Remote.State(d.ID, false)
		out = append(out, tvOutput{TVDevice: d, Online: online, Playback: p})
	}
	if s.Cast != nil {
		for _, d := range s.Cast.On() {
			p, online := s.Remote.State(d.ID, false)
			out = append(out, tvOutput{TVDevice: store.TVDevice{ID: d.ID, Name: d.Name}, Kind: d.Kind, Online: online, Playback: p})
		}
	}
	writeJSON(w, 200, map[string]any{"devices": out, "now_ms": time.Now().UnixMilli(), "pairing": prompt})
}

// stretchBefore and stretchMost are how much of a long list a client gets that knows only whole
// lists: some songs before the one that is on, and all of them together.
const (
	stretchBefore = 20
	stretchMost   = 200
)

// stretch makes p a list of its own out of the songs around the one that is on. Where it begins
// goes into the revision, which a client sends back as it got it along with a place in the list:
// unstretch then finds the very song, wherever the stretch of a later answer begins.
func stretch(p tv.Playback) tv.Playback {
	from := min(max(p.Index-stretchBefore, 0), max(len(p.Queue)-stretchMost, 0))
	p.Queue = p.Queue[from:min(from+stretchMost, len(p.Queue))]
	p.Index, p.Count, p.Revision = p.Index-from, len(p.Queue), p.Revision+"@"+strconv.Itoa(from)
	return p
}

// unstretch puts a command for a stretch into terms of the whole list; false: no such place.
func unstretch(c *tv.Command) bool {
	revision, at, ok := strings.Cut(c.Revision, "@")
	if !ok {
		return true
	}
	from, err := strconv.Atoi(at)
	if err != nil || from < 0 || c.Index < 0 || c.Index >= stretchMost {
		return false
	}
	c.Revision = revision
	if c.Action == "jump" || c.Action == "remove" {
		c.Index += from
	}
	return true
}

func (s *Server) tvSnapshot(w http.ResponseWriter, r *http.Request) { s.outputSnapshot(w, r, false) }

// outputSnapshot tells what an output plays. app: a list too long is answered with a stretch of
// it, for the apps, which know nothing of pages.
func (s *Server) outputSnapshot(w http.ResponseWriter, r *http.Request, app bool) {
	p, ok := s.Remote.State(r.PathValue("id"), true)
	if !ok {
		writeError(w, 409, "offline", tv.ErrOffline.Error())
		return
	}
	q := r.URL.Query()
	if q.Has("from") { // one page of the list, as it stands on the device
		queue := p.Queue
		from, _ := strconv.Atoi(q.Get("from"))
		from = min(max(from, 0), len(queue))
		p.Queue = nil
		writeJSON(w, 200, map[string]any{"playback": p, "from": from, "items": s.tvQueueItems(queue[from:min(from+listrules.Page, len(queue))], true)})
		return
	}
	if len(p.Queue) > tv.MaxQueue {
		if q.Get("relay") != "1" {
			if !app {
				checkQueue(w, len(p.Queue))
				return
			}
			p = stretch(p)
			writeJSON(w, 200, map[string]any{"playback": p, "items": s.tvQueueItems(p.Queue, true), "whole": false})
			return
		}
		p.Queue = nil
		writeJSON(w, 200, map[string]any{"playback": p, "items": s.tvQueueItems([]tv.Ref{p.Current}, true), "whole": false})
		return
	}
	rows := s.tvQueueItems(p.Queue, true)
	writeListJSON(w, r, len(rows), map[string]any{"playback": p, "items": rows})
}

func (s *Server) tvMetadata(refs []tv.Ref) []tvTrack {
	return s.tvQueueItems(refs, false)
}

// 仅输出快照带曲库格式。命令和心跳仍用原有的 tv.Ref，音箱接力回包保持不变。
func (s *Server) tvQueueItems(refs []tv.Ref, snapshot bool) []tvTrack {
	rows := make([]tvTrack, 0, len(refs))
	for _, ref := range refs {
		if t, ok := s.Library.Track(ref.ID); ok && ref.ID > 0 {
			item := tvTrackFrom(t)
			if snapshot {
				item.Format = clientFormat(t)
			}
			rows = append(rows, item)
			continue
		}
		rows = append(rows, tvTrack{ID: ref.ID, Online: ref.Online, Title: ref.Title, Artist: ref.Artist})
	}
	return rows
}

type tvCommandRequest struct {
	tv.Command
	Start     *int     `json:"index"` // distinguish a source without a selection from its first row
	LoadID    string   `json:"load_id"`
	Wait      bool     `json:"wait_for_confirmation"`
	Source    string   `json:"source"`
	SourceID  string   `json:"source_id"`
	Name      string   `json:"name"`
	TrackID   int64    `json:"track_id"`
	Ref       string   `json:"ref"` // the song of a list to begin with, when it is not in the library
	FromStart bool     `json:"from_start"`
	Only      string   `json:"only"`
	Order     string   `json:"order"`
	Picks     []int64  `json:"track_ids"`
	From      *relayed `json:"from"` // load what another output plays, instead of items
}

// TV apps keep the full queue. A cast renderer only receives playable entries.
func (s *Server) filterCast(w http.ResponseWriter, c *tv.Command) bool {
	total := len(c.Items)
	if c.Index < -1 || c.Index == -1 && c.Position != 0 || c.Action == "load" && c.Index >= total {
		writeError(w, 409, "bad_queue", "队列或进度无效")
		return false
	}
	var view library.SyncSnapshot
	if s.Library != nil {
		view = s.Library.Snapshot()
	}
	rows, at, err := library.OutputQueue(c.Items, c.Index, func(ref tv.Ref) error { return view.PushError(ref.ID, s.Stream.PushError) })
	if err != nil {
		writeError(w, 409, "cannot_push", err.Error())
		return false
	}
	if n := total - len(rows); n > 0 {
		reportSkipped(w)(n)
	}
	c.Items, c.Index = rows, max(at, 0)
	return true
}

func (s *Server) tvCommand(w http.ResponseWriter, r *http.Request) {
	var req tvCommandRequest
	if !tvJSON(w, r, &req, &req.Items) {
		return
	}
	c := req.Command
	if req.Start != nil {
		c.Index = *req.Start
	}
	c.Total = 0
	c.UndoLoad = req.LoadID
	if req.LoadID != "" && (c.Action != "pause" || len(req.LoadID) > 30) {
		writeError(w, 400, "bad_command", "只能撤回本次接力")
		return
	}
	if len(c.Items) > tv.MaxQueue || !validTVRefs(c.Items) || c.Position < 0 || c.Position > (7*24*time.Hour).Milliseconds() ||
		len(c.Revision) > 80 || len(c.Entry) > maxOnlineKey+64 || len(c.List) > 300 || len(c.PlaylistID) > 512 || !slices.Contains([]string{"", "loop", "shuffle", "one", "order"}, c.Mode) ||
		!slices.Contains([]string{"play", "pause", "stop", "next", "previous", "seek", "jump", "mode", "remove", "load", "insert", "volume"}, c.Action) ||
		c.Action == "volume" && (c.Volume == nil || *c.Volume < 0 || *c.Volume > 100) {
		writeError(w, 400, "bad_command", "播放指令无效")
		return
	}
	id := r.PathValue("id")
	kept := cast.Is(id) // this server plays it on the device: the list never leaves here
	if kept && !unstretch(&c) {
		writeError(w, 400, "bad_command", "播放指令无效")
		return
	}
	if req.From != nil {
		if c.Action != "load" || len(c.Items) != 0 || req.Source != "" {
			writeError(w, 400, "bad_command", "每次只发送一个队列")
			return
		}
		items, index, ok := s.relay(w, r, *req.From)
		if !ok {
			return
		}
		if !kept && len(items) > tv.MaxQueue {
			if index < 0 || index >= len(items) {
				writeError(w, 409, "moved", "播放位置已变化")
				return
			}
			items, index = tvAvailable(s, items, index)
			c.Total = len(items)
			items, index = tvWindow(items, index, c.Mode == "shuffle")
		}
		if kept && c.Index == -1 && req.From.Session != "" && req.From.Swap == nil {
			index = -1
		}
		c.Items, c.Index = refsOf(items), index
	}
	if req.Source != "" {
		if c.Action != "load" || len(c.Items) != 0 {
			writeError(w, 400, "bad_command", "每次只发送一个队列")
			return
		}
		list, songs, _, total, ok := s.tvList(w, r, req.Source, req.SourceID, req.Name, req.Picks, req.Only, req.Order, !kept, kept)
		if !ok {
			return
		}
		drift := req.Source == "picks" && strings.TrimSpace(req.Name) == ""
		c.Drift, c.List = &drift, list
		key, rules := s.playlistScope(r, req.Source, req.SourceID, req.Only)
		if rules.Ordered || req.Source == "folder" && req.FromStart {
			c.Mode = "order"
		} else if req.Source == "library_random" {
			c.Mode = "shuffle"
		}
		if rules.Remember {
			c.PlaylistID, c.SessionMS = key, time.Now().UnixMilli()
		}
		at, found := startOf(songs, req.Ref, req.TrackID)
		switch {
		case !found:
			writeError(w, 409, "bad_queue", "没有可播放的队列，或选中的曲目已移走")
			return
		case at >= 0:
			c.Index = at
		case kept && req.Start != nil:
			// An explicit index, including zero, takes precedence over saved progress.
		case req.FromStart && req.Source == "folder":
			c.Index, c.Position = 0, 0
		case c.Position == 0 && c.Index == 0:
			if idx, savedPos, ok := resumeStart(songs, s.resumeOf(r.Context(), key, rules, songs)); ok {
				c.Index, c.Position = idx, savedPos
				at = idx
			}
		}
		if kept && req.Start == nil && at < 0 && c.Position == 0 {
			c.Index = -1
		}
		if !kept && total > tv.MaxQueue && c.Index >= 0 && c.Index < len(songs) {
			c.Total = total
			if at < 0 && c.Index == 0 && c.Position == 0 && c.Mode == "shuffle" {
				c.Index = -1
			}
			songs, c.Index = tvWindow(songs, c.Index, c.Mode == "shuffle")
		}
		c.Items = make([]tv.Ref, 0, len(songs))
		for _, x := range songs {
			c.Items = append(c.Items, tv.Ref{ID: x.ID, Online: x.Online, Title: x.Title, Artist: x.Artist})
		}
	}
	if req.Source == "" && req.From == nil && c.Action == "load" {
		// 本机有整份队列时只上传电视能装下的一段。总数放在查询参数，旧服可忽略。
		if total, ok := queryInt(r, "total", 0); !kept && ok && total > tv.MaxQueue && c.Index >= 0 && c.Index < len(c.Items) {
			c.Total = total
			c.Items, c.Index = tvAvailable(s, c.Items, c.Index)
		}
		if c.Drift == nil {
			legacy := len(c.Items) == 1
			c.Drift = &legacy
		}
		if *c.Drift && len(c.Items) == 1 && c.Index == 0 {
			for _, id := range s.withRandom(c.Items[0].ID, kept)[1:] {
				c.Items = append(c.Items, tv.Ref{ID: id})
			}
		}
	}
	if kept && (c.Action == "load" || c.Action == "insert") && len(c.Items) > 0 && !s.filterCast(w, &c) {
		return
	}
	// 电视会把同一批引用再发给 resolve。曲库歌只需编号，避免长标题撑破请求上限。
	if c.Total > 0 {
		for i, x := range c.Items {
			if x.ID > 0 {
				c.Items[i] = tv.Ref{ID: x.ID}
			}
		}
	}
	if c.Action == "load" || c.Action == "insert" {
		if len(c.Items) == 0 || c.Action == "load" && (c.Index < 0 || c.Index >= len(c.Items)) || c.Action == "insert" && (len(c.Items) != 1 || c.QueueMode != "next" && c.QueueMode != "last") {
			writeError(w, 409, "bad_queue", "没有可播放的队列，或选中的曲目已移走")
			return
		}
		check := c.Items
		if req.Source != "" || req.From != nil { // taken from here just now
			check = c.Items[c.Index : c.Index+1]
		}
		for _, song := range check {
			if song.ID > 0 {
				if _, ok := s.Library.Track(song.ID); !ok {
					writeError(w, 404, "no_track", "队列中有曲目已离开曲库")
					return
				}
			} else if !strings.Contains(song.Online, ":") {
				writeError(w, 400, "bad_track", "队列中有无法识别的曲目")
				return
			}
		}
	}
	if !s.requireHomeControl(w, r) {
		return
	}
	result, err := s.Remote.Submit(id, c)
	if errors.Is(err, tv.ErrOffline) || errors.Is(err, tv.ErrMoved) {
		writeError(w, 409, "tv_unavailable", err.Error())
		return
	}
	s.Log.Info("电视　接收操作", "指令", result.ID, "动作", c.Action, "曲目数", len(c.Items))
	if req.Wait {
		s.confirmTVHandoff(w, r, id, result.ID)
		return
	}
	writeJSON(w, 202, struct {
		tv.Result
		Skipped int `json:"skipped,omitempty"`
	}{result, skippedCount(w)})
}

func (s *Server) tvCommandStatus(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, s.Remote.Status(r.PathValue("id"), r.PathValue("command")))
}

func (s *Server) tvCommandCancel(w http.ResponseWriter, r *http.Request) {
	s.Remote.Cancel(r.PathValue("id"), r.PathValue("command"))
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) tvResolve(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Items tv.Refs `json:"items"`
	}
	if !tvJSON(w, r, &req, &req.Items) {
		return
	}
	if len(req.Items) > tv.MaxQueue || !validTVRefs(req.Items) {
		writeError(w, 400, "bad_queue", "队列无效")
		return
	}
	writeListJSON(w, r, len(req.Items), map[string]any{"tracks": s.tvMetadata(req.Items)})
}

func (s *Server) tvPending(w http.ResponseWriter, r *http.Request) {
	id, _ := r.Context().Value(tvDeviceKey{}).(string)
	result := s.Remote.Status(id, r.URL.Query().Get("command"))
	writeJSON(w, 200, map[string]bool{"pending": result.State == "pending"})
}
