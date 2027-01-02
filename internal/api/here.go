package api

import (
	"context"
	"errors"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/listrules"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

// 网页、原生客户端和电视的本机播放共用在线版本解析。

// heardFor is how long the address of an online song is used again. A browser asks for a song
// in several pieces.
const heardFor = 20 * time.Minute

type here struct {
	mu      sync.Mutex
	found   map[string]*heard
	streams map[localSong]localStream
	plays   map[store.PlayOwner]*localPlay
	now     func() time.Time // 测试用同一个时钟推进取流和进度
}

type heard struct {
	once sync.Once
	at   time.Time
	rt   *routing.Route
	err  error
}

// take finds an online song, once for all the pieces of it.
func (h *here) take(key string, find func() (*routing.Route, error)) *heard {
	h.mu.Lock()
	now := h.clock()
	for k, x := range h.found {
		if now.Sub(x.at) > heardFor {
			delete(h.found, k)
		}
	}
	x := h.found[key]
	if x == nil {
		x = &heard{at: now}
		if h.found == nil {
			h.found = map[string]*heard{}
		}
		h.found[key] = x
	}
	h.mu.Unlock()
	x.once.Do(func() { x.rt, x.err = find() })
	if x.err != nil {
		h.drop(key, x)
	}
	return x
}

func (h *here) drop(key string, x *heard) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.found[key] == x {
		delete(h.found, key)
	}
}

// 只复用选好的版本。每次从头播放时重新打开，才会用到刚存好的副本。
func (s *Server) takeOnline(r *http.Request, key string) *heard {
	return s.here.take(key, func() (*routing.Route, error) {
		// 同一首的其他请求可能还在等，不跟着第一个请求取消。
		ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), 20*time.Second)
		defer cancel()
		title, artist := r.URL.Query().Get("title"), r.URL.Query().Get("artist")
		if len(title)+len(artist) > 600 {
			title, artist = "", ""
		}
		f, err := s.Router.TakeOnline(ctx, key, title, artist)
		if err != nil {
			return nil, err
		}
		return routing.FromOnline(f), nil
	})
}

func (s *Server) proxyOnline(w http.ResponseWriter, r *http.Request, key string, x *heard, download, preload bool) {
	owner := playbackOwner(r)
	song := localSong{owner, key}
	rng := strings.ReplaceAll(r.Header.Get("Range"), " ", "")
	// 拖动和断点续传必须沿用这次播放选好的字节流。预取另开，不影响正式播放。
	var open stream.Opener
	if !preload && !download && rng != "" && !strings.HasPrefix(rng, "bytes=0-") {
		open = s.here.continueStream(song, x.rt)
	}
	if open == nil {
		open = s.Dispatcher.Open(x.rt, online.Player{Browser: true})
	}
	s.Stream.ProxyHere(w, r, func(ctx context.Context, span string) (*http.Response, error) {
		resp, err := open(ctx, span)
		if err != nil {
			if ctx.Err() == nil && !preload {
				s.here.drop(key, x)
			}
			return nil, err
		}
		// 取到音频只记下实际版本。HEAD、短探测、离线下载不建立播放记录。
		if !download && owner.Device != "" && r.Method == http.MethodGet &&
			(resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusPartialContent) &&
			(resp.ContentLength < 0 || resp.ContentLength > 1024) {
			s.here.loaded(song, x.rt, open, preload)
		}
		return resp, nil
	}, key, x.rt.Label())
}

// 预取只尝试已知、启用且可播的原版本。正式取歌的 TakeOnline 还会换源、记下
// 放不了的歌和继续找后两首，不能借它做预取，也不往跨请求复用的 here 里放。
func (s *Server) preloadOnline(w http.ResponseWriter, r *http.Request, key string) {
	sources := s.Router.Online
	if len(key) > maxOnlineKey || sources == nil || s.Dispatcher == nil || s.Dispatcher.Open == nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	c, ok := sources.Song(key)
	_, _, byName := online.ByName(key)
	if !ok || byName || c.Restricted || !sources.Enabled(c.Source) {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if _, dead := sources.Dead(key, c.Title, c.Artist); dead {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	var f *online.Found
	if s.Router.CachedKey != nil {
		f = s.Router.CachedKey(key)
	}
	if f == nil {
		ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
		defer cancel()
		f, _ = sources.Take(ctx, key)
	}
	if f == nil || f.Candidate.Restricted || f.Candidate.Source != c.Source || f.Candidate.ID != c.ID || !sources.Enabled(c.Source) || r.Context().Err() != nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	s.proxyOnline(w, r, key, &heard{rt: routing.FromOnline(f)}, false, true)
}

// hereAudio sends a song to the browser: ?track= one of the library, ?online= one a search has
// shown. index=1 gives a browser that cannot find its way in FLAC one that says where what is.
func (s *Server) hereAudio(w http.ResponseWriter, r *http.Request) {
	// 同一浏览器的其他标签页可能已切换账号。额外核对网页看到的服务和用户，
	// 不用它们代替成员鉴权。单列预取参数，让旧服务也不会误进正式在线取歌。
	if owner := r.Header.Get("X-TrackFerry-Preload"); owner != "" && r.URL.Path == "/api/here/audio" {
		p, _ := principalFromContext(r.Context())
		server, err := s.Store.ServerID(r.Context())
		if err != nil || server == "" || p.Kind != PrincipalUser || owner != server+":"+strconv.FormatInt(p.UserID, 10) || r.URL.Query().Has("online") {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		w.Header().Set("X-TrackFerry-Preload", "1")
		if key := r.URL.Query().Get("preload_online"); key != "" {
			s.preloadOnline(w, r, key)
			return
		}
	}
	if key := r.URL.Query().Get("online"); key != "" {
		if len(key) > maxOnlineKey || s.Dispatcher == nil || s.Dispatcher.Open == nil {
			writeError(w, http.StatusNotFound, "no_audio", "这首放不了")
			return
		}
		x := s.takeOnline(r, key)
		switch {
		case errors.Is(x.err, online.ErrGone):
			writeError(w, http.StatusNotFound, "gone", x.err.Error())
		case online.SourceUnavailable(key, x.err):
			writeProblem(w, 503, "source_unavailable", "未取得在线播放地址", online.Failure(key, x.err, "本机播放 · HTTP 503"))
		case x.err != nil:
			writeProblem(w, 502, "no_audio", "这首放不了："+x.err.Error(), online.Failure(key, x.err, "本机播放 · HTTP 502"))
		default:
			s.proxyOnline(w, r, key, x, false, false)
		}
		return
	}
	id, _ := strconv.ParseInt(r.URL.Query().Get("track"), 10, 64)
	t, ok := s.Library.Track(id)
	if !ok {
		writeError(w, http.StatusNotFound, "no_track", "曲库里没有这首歌了")
		return
	}
	kbps, _ := strconv.Atoi(r.URL.Query().Get("kbps"))
	if plainWMA(t) || stream.NeedsCopy(t) || t.Cue.OriginalFormat() != "" {
		s.serveCompatible(w, r, t, kbps, false)
		return
	}
	label := strings.Trim(t.Artist+" - "+t.Title, " -")
	if kbps > 0 && s.smaller(t, kbps) {
		// A smaller copy, for a slow connection. Not made: the original, rather than nothing.
		aac := r.URL.Query().Get("codec") == "aac"
		made := s.Stream.HasAt(t.Path, kbps, aac)
		start := time.Now()
		err := s.Stream.SongHereAt(w, r, t.Path, label, kbps, aac)
		switch {
		case err == nil:
			if !made {
				s.Log.Info("转码　网页要小一点的", "歌", label, "码率", kbps, "AAC", aac && s.Stream.AAC(), "用时ms", time.Since(start).Milliseconds())
			}
			return
		case r.Context().Err() != nil: // the browser moved on
			return
		}
		s.Log.Warn("转码　网页要的码率没转成，放原文件", "歌", label, "码率", kbps, "原因", err)
	}
	if err := s.Stream.SongHere(w, r, t.Path, label, r.URL.Query().Get("index") == "1"); err != nil {
		if errors.Is(err, stream.ErrHLSNeedsFFmpeg) {
			writeError(w, http.StatusNotImplemented, "no_ffmpeg", err.Error())
			return
		}
		writeError(w, http.StatusNotFound, "no_audio", "这首歌暂时读不到")
	}
}

// smaller reports whether a song at kbps is a real saving over its original: always for a
// lossless one, else when the original is clearly larger (or its rate is unknown).
func (s *Server) smaller(t store.TrackRow, kbps int) bool {
	if t.Cue != nil && t.Cue.Local == nil || !stream.Rate(kbps) {
		return false
	}
	if s.Library != nil && s.Library.OriginalOnly(t.Path) && (s.Stream == nil || !s.Stream.FFmpeg()) {
		return false
	}
	if audio.Lossless(t.Format) || stream.Lossless(filepath.Ext(t.Path)) {
		return true
	}
	v := s.trackTech(t)
	return v.Kbps == 0 || v.Kbps > kbps*11/10
}

// hereList lists the songs of something to play through in the browser.
func (s *Server) hereList(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	type song struct {
		ID         int64  `json:"id"`
		Online     string `json:"online,omitempty"`
		Ref        string `json:"ref,omitempty"`
		Source     string `json:"source,omitempty"`
		Origin     string `json:"origin,omitempty"`
		Title      string `json:"title"`
		Artist     string `json:"artist"`
		Album      string `json:"album,omitempty"`
		Cover      string `json:"cover,omitempty"`
		DurationMS int64  `json:"duration_ms"`
	}
	var list string
	var songs []listSong
	if q.Get("source") == "random" { // what comes after a song that was put on alone
		list = "接着随机放"
		for _, id := range s.following(listrules.Follow) {
			if t, ok := s.Library.Track(id); ok {
				songs = append(songs, listSong{Item: takeover.Item{ID: t.ID, Title: t.Title, Artist: t.Artist}, Album: t.Album, Cover: t.Cover, DurationMS: t.DurationMS})
			}
		}
	} else {
		var ok bool
		if list, songs, ok = s.collectSongs(w, r, q.Get("source"), q.Get("id"), q.Get("name"), nil, q.Get("only"), q.Get("order"), false); !ok {
			return
		}
	}
	out := make([]song, 0, len(songs))
	for _, x := range songs {
		out = append(out, song{x.ID, x.Online, x.Ref, x.Source, x.Origin, x.Title, x.Artist, x.Album, x.Cover, x.DurationMS})
	}
	key, rules := s.playlistScope(r, q.Get("source"), q.Get("id"), q.Get("only"))
	resume := s.resumeOf(r.Context(), key, rules, songs)
	writeListJSON(w, r, len(out), map[string]any{"list": list, "songs": out, "playlist_id": key, "listening": rules, "resume": resume})
}
