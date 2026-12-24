package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/names"
	"trackferry/internal/playlist"
	"trackferry/internal/sessions"
	"trackferry/internal/store"
)

// 播放会话：这台设备自己的播放列表，存在服务端，设备只拿眼前一段。

const (
	// 一次传完：要么整份建好，要么什么都没有，断了重发也不会剩半份。只传编号时 17 万首约 2.5 MB。
	sessionBody   = 16 << 20
	sessionOpsMax = 200
	windowMax     = 500
	windowBefore  = 50
	windowAfter   = 200
	findMax       = 100
	maxPositionMS = int64(7 * 24 * time.Hour / time.Millisecond)
)

// sessionSong 是列表里的一首歌：曲库的只有 id，在线的带 online 和自己的资料。请求和返回用同一种写法。
type sessionSong struct {
	ID         int64  `json:"id,omitempty"`
	Online     string `json:"online,omitempty"`
	Source     string `json:"source,omitempty"`
	Origin     string `json:"origin,omitempty"`
	Title      string `json:"title,omitempty"`
	Artist     string `json:"artist,omitempty"`
	Album      string `json:"album,omitempty"`
	Cover      string `json:"cover,omitempty"`
	DurationMS int64  `json:"duration_ms,omitempty"`
}

type sessionEntry struct {
	Slot  int    `json:"slot"`
	Index int    `json:"index"`
	Round int    `json:"round"`
	Kind  string `json:"kind"` // listed | queued | auto
	sessionSong
	Playable bool   `json:"playable"`
	Why      string `json:"why,omitempty"`
}

type sessionView struct {
	ID         string         `json:"id"`
	Rev        uint64         `json:"rev"`
	Total      int            `json:"total"`
	Mode       playlist.Mode  `json:"mode"`
	At         int            `json:"at"`    // 当前条目号；列表空了是 -1
	Index      int            `json:"index"` // 当前是第几首，从 0 数
	Round      int            `json:"round"`
	PositionMS int64          `json:"position_ms"`
	Seq        int64          `json:"seq"`
	Saved      bool           `json:"saved"`
	UsedAt     time.Time      `json:"used_at"`
	Window     []sessionEntry `json:"window,omitzero"` // 没有这一项表示手里的不用换
	Current    *sessionEntry  `json:"current,omitempty"`
	Gone       []int          `json:"gone,omitempty"`
	Playing    []string       `json:"playing,omitempty"`
	Skipped    int            `json:"skipped,omitempty"`
}

func sessionViewOf(st sessions.State) sessionView {
	return sessionView{ID: st.ID, Rev: st.Rev, Total: st.Total, Mode: st.Mode, At: st.Current.Slot, Index: st.Current.Index,
		Round: st.Current.Round, PositionMS: st.PositionMS, Seq: st.Seq, Saved: st.Saved, UsedAt: st.UsedAt.UTC()}
}

// sessionOwner 是请求来自哪个账号的哪次登录。固定令牌不是一台设备，没有自己的播放列表。
func (s *Server) sessionOwner(w http.ResponseWriter, r *http.Request) (sessions.Owner, bool) {
	if s.Sessions == nil || s.Library == nil {
		writeError(w, http.StatusServiceUnavailable, "no_sessions", "播放列表服务暂不可用")
		return sessions.Owner{}, false
	}
	p, _ := principalFromContext(r.Context())
	switch {
	case p.Kind == PrincipalUser && p.DeviceID != "":
		return store.AppOwner(p.UserID, p.DeviceID), true
	case p.Kind == PrincipalUser && p.SessionToken != "":
		return store.WebOwner(p.UserID, p.SessionToken), true
	}
	writeError(w, http.StatusForbidden, "forbidden", "只有登录的浏览器或客户端有自己的播放列表")
	return sessions.Owner{}, false
}

func sessionError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, sessions.ErrNotFound):
		writeError(w, http.StatusNotFound, "no_session", err.Error())
	case errors.Is(err, playlist.ErrMode):
		writeError(w, http.StatusBadRequest, "bad_mode", err.Error())
	case errors.Is(err, errSource):
		writeError(w, http.StatusBadRequest, "unsupported_source", err.Error())
	case errors.Is(err, errSessionSong):
		writeError(w, http.StatusBadRequest, "bad_list", err.Error())
	default:
		writeError(w, http.StatusInternalServerError, "internal", err.Error())
	}
}

var (
	errSource      = errors.New("这个版本的 TrackFerry 还不能从这里建播放列表")
	errSessionSong = errors.New("列表里有一首歌说不清是哪首")
)

// expandSource 把来源展开成歌，按来源里的顺序；用不了的留一个空位，这样「从第几首开始」不会错位。
// 歌单、歌手、文件夹这些来源以后加在这里，建会话和插播就都有了。
func (s *Server) expandSource(_ context.Context, raw json.RawMessage) ([]playlist.Song, error) {
	var kind struct {
		Type string `json:"type"`
	}
	if json.Unmarshal(raw, &kind) != nil {
		return nil, errSessionSong
	}
	switch kind.Type {
	case "songs":
		var in struct {
			Type  string   `json:"type"`
			Songs songList `json:"songs"`
		}
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.DisallowUnknownFields()
		if dec.Decode(&in) != nil {
			return nil, errSessionSong
		}
		return s.pickSongs(in.Songs), nil
	}
	return nil, errSource
}

// songList 边读边收成编号：整个数组先读成 sessionSong 的话，一个 16 MB 的请求会占掉几百 MB 内存。
type songList []playlist.Song

func (l *songList) UnmarshalJSON(b []byte) error {
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	if open, err := dec.Token(); err != nil || open != json.Delim('[') {
		return errSessionSong
	}
	for dec.More() {
		var x sessionSong
		if dec.Decode(&x) != nil {
			return errSessionSong
		}
		song, err := x.song()
		if err != nil {
			return err
		}
		*l = append(*l, song)
	}
	return nil
}

func (x sessionSong) song() (playlist.Song, error) {
	switch {
	case x.ID > 0 && x.Online == "":
		return playlist.Song{ID: x.ID}, nil
	case x.ID == 0 && x.Online != "" && len(x.Online) <= 512 && len(x.Source)+len(x.Origin) <= 200 &&
		len(x.Title) <= 300 && len(x.Artist) <= 300 && len(x.Album) <= 300 && len(x.Cover) <= 2000 && x.DurationMS >= 0:
		return playlist.Song{Online: &playlist.Online{Source: x.Source, Origin: x.Origin, Key: x.Online, Title: x.Title, Artist: x.Artist, Album: x.Album, Cover: x.Cover, DurationMS: x.DurationMS}}, nil
	}
	return playlist.Song{}, errSessionSong
}

// pickSongs 核对直接点名的歌。曲库里没有的换成空位。
func (s *Server) pickSongs(in []playlist.Song) []playlist.Song {
	view := s.Library.Snapshot()
	for i, x := range in {
		if _, ok := view.Track(x.ID); x.Online == nil && !ok {
			in[i] = playlist.Song{}
		}
	}
	return in
}

func noSong(x playlist.Song) bool { return x == playlist.Song{} }

// showSongs 给出条目现在的资料。每次都从曲库现查，会话里不留曲库歌的资料：这首不再对他开放时，
// 旧会话里也只剩一个放不了的空条目。以后按成员限制歌曲范围，也加在这里和 pickSongs。
func (s *Server) showSongs(in []playlist.Entry) []sessionEntry {
	out := make([]sessionEntry, len(in))
	view := s.Library.Snapshot()
	for i, e := range in {
		x := sessionEntry{Slot: e.Slot, Index: e.Index, Round: e.Round, Playable: true,
			Kind: [...]string{playlist.Listed: "listed", playlist.Queued: "queued", playlist.Auto: "auto"}[e.Kind]}
		if o := e.Song.Online; o != nil {
			x.sessionSong = sessionSong{Online: o.Key, Source: o.Source, Origin: o.Origin, Title: o.Title, Artist: o.Artist, Album: o.Album, Cover: o.Cover, DurationMS: o.DurationMS}
			if s.Router == nil || s.Router.Online == nil {
				x.Playable, x.Why = false, "没有开线上音源"
			} else if why, dead := s.Router.Online.Dead(o.Key, o.Title, o.Artist); dead {
				x.Playable, x.Why = false, why
			}
		} else if t, ok := view.Track(e.Song.ID); ok {
			x.sessionSong = sessionSong{ID: t.ID, Title: t.Title, Artist: t.Artist, Album: t.Album, Cover: t.Cover, DurationMS: t.DurationMS}
		} else {
			x.Playable, x.Why = false, "曲库里没有这首歌了"
		}
		out[i] = x
	}
	return out
}

// answerSession 返回一份会话和当前这首前后的窗口。
func (s *Server) answerSession(w http.ResponseWriter, r *http.Request, code int, owner sessions.Owner, id string, skipped int) {
	var st sessions.State
	var window []playlist.Entry
	if err := s.Sessions.View(r.Context(), owner, id, func(now sessions.State, l *playlist.List) {
		st = now
		window, _ = l.Around(now.Current.Slot, windowBefore, windowAfter)
	}); err != nil {
		sessionError(w, err)
		return
	}
	out := sessionViewOf(st)
	out.Window, out.Skipped = s.showSongs(window), skipped
	writeJSON(w, code, out)
}

func (s *Server) playSessionCreate(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	var req struct {
		Key        string          `json:"key"` // 重发时不会建两份
		Source     json.RawMessage `json:"source"`
		Start      *int            `json:"start"` // 从来源的第几首开始，从 0 数；不给就由模式决定
		Mode       playlist.Mode   `json:"mode"`
		PositionMS int64           `json:"position_ms"`
	}
	if !readJSONLimit(w, r, &req, sessionBody) {
		return
	}
	if !goodKey(req.Key) || req.PositionMS < 0 || req.PositionMS > maxPositionMS {
		writeError(w, http.StatusBadRequest, "bad_request", "请求少了 key，或播放进度无效")
		return
	}
	songs, err := s.expandSource(r.Context(), req.Source)
	if err != nil {
		sessionError(w, err)
		return
	}
	start := -1
	if req.Start != nil {
		if start = *req.Start; start < 0 || start >= len(songs) {
			writeError(w, http.StatusBadRequest, "bad_list", "要从哪首开始说不清")
			return
		}
		if noSong(songs[start]) {
			writeError(w, http.StatusConflict, "track_moved", "这首已不在曲库里，刷新后再试")
			return
		}
		for _, x := range songs[:start] {
			if noSong(x) {
				start--
			}
		}
	}
	asked := len(songs)
	songs = slices.DeleteFunc(songs, noSong)
	if len(songs) == 0 {
		writeError(w, http.StatusNotFound, "empty", "这里面没有能放的歌")
		return
	}
	id, err := s.Sessions.Create(r.Context(), owner, req.Key, songs, start, req.Mode, req.PositionMS)
	if err != nil {
		sessionError(w, err)
		return
	}
	s.answerSession(w, r, http.StatusCreated, owner, id, asked-len(songs))
}

func goodKey(key string) bool { return key != "" && len(key) <= 64 }

func (s *Server) playSessionList(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	ids, err := s.Sessions.IDs(r.Context(), owner)
	if err != nil {
		sessionError(w, err)
		return
	}
	out := []sessionView{}
	for _, id := range ids {
		var st sessions.State
		if err := s.Sessions.View(r.Context(), owner, id, func(now sessions.State, _ *playlist.List) { st = now }); errors.Is(err, sessions.ErrNotFound) {
			continue // 刚删掉，或者存的数据坏了
		} else if err != nil {
			sessionError(w, err)
			return
		}
		v := sessionViewOf(st)
		if v.At >= 0 {
			v.Current = &s.showSongs([]playlist.Entry{st.Current})[0]
		}
		out = append(out, v)
	}
	writeJSON(w, http.StatusOK, map[string]any{"sessions": out})
}

// playSessionDelete 删掉一份；没给编号时清掉这台设备的全部。
func (s *Server) playSessionDelete(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	if err := s.Sessions.Delete(r.Context(), owner, r.PathValue("id")); err != nil {
		sessionError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) playSessionRestore(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	if err := s.Sessions.Restore(r.Context(), owner, id); err != nil {
		sessionError(w, err)
		return
	}
	s.answerSession(w, r, http.StatusOK, owner, id, 0)
}

// queryInt 读一个不小于 0 的整数，没给时用 fallback。
func queryInt(r *http.Request, name string, fallback int) (int, bool) {
	v := r.URL.Query().Get(name)
	if v == "" {
		return fallback, true
	}
	n, err := strconv.Atoi(v)
	return n, err == nil && n >= 0
}

func (s *Server) playSessionWindow(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	q := r.URL.Query()
	around, ok1 := queryInt(r, "around", -1)
	before, ok2 := queryInt(r, "before", windowBefore)
	after, ok3 := queryInt(r, "after", windowAfter)
	from, ok4 := queryInt(r, "from", 0)
	limit, ok5 := queryInt(r, "limit", 100)
	if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || q.Has("from") && q.Has("around") {
		writeError(w, http.StatusBadRequest, "bad_window", "要取哪一段说不清")
		return
	}
	before = min(before, windowMax-1)
	after = min(after, windowMax-1-before)
	var st sessions.State
	var window []playlist.Entry
	var gone []int
	if err := s.Sessions.View(r.Context(), owner, r.PathValue("id"), func(now sessions.State, l *playlist.List) {
		st = now
		switch {
		case q.Has("from"):
			window = l.Page(from, min(limit, windowMax))
		case around < 0:
			window, _ = l.Around(now.Current.Slot, before, after)
		default:
			found := false
			if window, found = l.Around(around, before, after); !found {
				gone = []int{around}
			}
		}
	}); err != nil {
		sessionError(w, err)
		return
	}
	out := sessionViewOf(st)
	out.Window, out.Gone = s.showSongs(window), gone
	writeJSON(w, http.StatusOK, out)
}

// playSessionFind 在整份列表里按歌名、歌手和专辑找，返回在第几首。规则和曲库搜索一样。
func (s *Server) playSessionFind(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	q := r.URL.Query().Get("q")
	terms := library.Terms(q)
	if len(terms) == 0 || len(q) > 300 {
		writeError(w, http.StatusBadRequest, "bad_query", "输入歌名或歌手再找")
		return
	}
	var all []playlist.Entry
	var rev uint64
	if err := s.Sessions.View(r.Context(), owner, r.PathValue("id"), func(now sessions.State, l *playlist.List) {
		rev, all = now.Rev, l.Page(0, l.Len())
	}); err != nil {
		sessionError(w, err)
		return
	}
	view, total := s.Library.Snapshot(), 0
	var hits []playlist.Entry
	for i, e := range all {
		if i%1000 == 0 && r.Context().Err() != nil {
			return
		}
		var fits bool
		if o := e.Song.Online; o == nil {
			fits = view.Fits(e.Song.ID, terms)
		} else {
			hay := names.Norm(o.Title + o.Artist + o.Album)
			fits = !slices.ContainsFunc(terms, func(term string) bool { return !strings.Contains(hay, term) })
		}
		if fits {
			if total++; len(hits) < findMax {
				hits = append(hits, e)
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"rev": rev, "total": total, "songs": s.showSongs(hits)})
}

// playSessionOrder 给出整份顺序，设备断网后靠它接着放。格式就是 internal/playlist 的存取格式。
func (s *Server) playSessionOrder(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	var body []byte
	if err := s.Sessions.View(r.Context(), owner, r.PathValue("id"), func(_ sessions.State, l *playlist.List) { body = l.Encode() }); err != nil {
		sessionError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.Itoa(len(body)))
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(body)
}

type sessionOp struct {
	Op         string          `json:"op"`
	Key        string          `json:"key"`
	Slot       *int            `json:"slot"`
	Round      *int            `json:"round"`
	PositionMS int64           `json:"position_ms"`
	Seq        int64           `json:"seq"`
	Paused     bool            `json:"paused"`
	Where      string          `json:"where"` // next | end
	Source     json.RawMessage `json:"source"`
	Song       *sessionSong    `json:"song"`
	After      *int            `json:"after"`
	Mode       playlist.Mode   `json:"mode"`
}

var errOp = errors.New("有一个操作说不清")

// readOp 核对一个操作。skipped 是曲库里已经没有、所以没带上的歌。
func (s *Server) readOp(ctx context.Context, x sessionOp) (op sessions.Op, skipped int, err error) {
	op = sessions.Op{Do: x.Op, Key: x.Key, PositionMS: x.PositionMS, Seq: x.Seq, Paused: x.Paused, Last: x.Where == "end", Mode: x.Mode}
	bad := x.Op != sessions.At && !goodKey(x.Key)
	switch x.Op {
	case sessions.At, sessions.Remove, sessions.Move, sessions.Swap:
		if x.Slot == nil {
			return op, 0, errOp
		}
		op.Slot = *x.Slot
	}
	switch x.Op {
	case sessions.At:
		if bad = x.Round == nil || x.Seq <= 0 || x.PositionMS < 0 || x.PositionMS > maxPositionMS; !bad {
			op.Round = *x.Round
		}
	case sessions.Move:
		if bad = bad || x.After == nil; !bad {
			op.After = *x.After
		}
	case sessions.Mode:
		if !x.Mode.Valid() {
			return op, 0, playlist.ErrMode
		}
	case sessions.Insert:
		if bad = bad || x.Where != "next" && x.Where != "end"; !bad {
			op.Songs, err = s.expandSource(ctx, x.Source)
		}
	case sessions.Swap:
		if bad = bad || x.Song == nil; !bad {
			var song playlist.Song
			if song, err = x.Song.song(); err == nil {
				op.Songs = s.pickSongs([]playlist.Song{song})
			}
		}
	case sessions.Remove, sessions.Clear:
	default:
		bad = true
	}
	if bad {
		return op, 0, errOp
	}
	asked := len(op.Songs)
	op.Songs = slices.DeleteFunc(op.Songs, noSong)
	return op, asked - len(op.Songs), err
}

func (s *Server) playSessionOps(w http.ResponseWriter, r *http.Request) {
	owner, ok := s.sessionOwner(w, r)
	if !ok {
		return
	}
	var req struct {
		Rev uint64      `json:"rev"`
		Ops []sessionOp `json:"ops"`
	}
	if !readJSONLimit(w, r, &req, sessionBody) {
		return
	}
	if len(req.Ops) == 0 || len(req.Ops) > sessionOpsMax {
		writeError(w, http.StatusBadRequest, "bad_ops", "一次要有 1 到 200 个操作")
		return
	}
	// 先全部核对再动手：有一个说不清就一个都不做。
	ops, skipped := make([]sessions.Op, 0, len(req.Ops)), 0
	for _, x := range req.Ops {
		op, missing, err := s.readOp(r.Context(), x)
		if errors.Is(err, errOp) {
			writeError(w, http.StatusBadRequest, "bad_ops", err.Error())
			return
		}
		if err != nil {
			sessionError(w, err)
			return
		}
		skipped += missing
		if missing > 0 && len(op.Songs) == 0 {
			continue // 要插的、要换的都不在曲库了
		}
		ops = append(ops, op)
	}
	res, err := s.Sessions.Apply(r.Context(), owner, r.PathValue("id"), req.Rev, ops, windowBefore, windowAfter)
	if err != nil {
		sessionError(w, err)
		return
	}
	out := sessionViewOf(res.State)
	out.Gone, out.Playing, out.Skipped = res.Gone, res.Playing, skipped
	if res.Changed {
		out.Window = s.showSongs(res.Window)
	}
	writeJSON(w, http.StatusOK, out)
}
