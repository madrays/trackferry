package api

import (
	"context"
	"net/http"
	"time"

	"trackferry/internal/lists"
	"trackferry/internal/online"
	"trackferry/internal/tv"
)

// tvChartEntry is one song of a chart as the television reads it: a library song comes as a
// tvTrack (no file paths), an online one by its key.
type tvChartEntry struct {
	Why        string   `json:"why,omitempty"`
	Title      string   `json:"title"`
	Artist     string   `json:"artist"`
	Album      string   `json:"album,omitempty"`
	DurationMS int64    `json:"duration_ms,omitempty"`
	State      string   `json:"state"` // library | online | missing
	Track      *tvTrack `json:"track,omitempty"`
	Cover      string   `json:"cover,omitempty"`
	Key        string   `json:"key,omitempty"`
	Source     string   `json:"source,omitempty"`
	Origin     string   `json:"origin,omitempty"` // Subsonic 服务器上的歌背后的原始平台
	ByName     bool     `json:"by_name,omitempty"`
}

// tvChart is one chart, rank by rank, the same chart the web page shows.
func (s *Server) tvChart(w http.ResponseWriter, r *http.Request) {
	if !s.hasLists(w) {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()
	l, es, ok := s.listOf(ctx, w, "chart:"+r.PathValue("platform")+":"+r.PathValue("key"))
	if !ok {
		return
	}
	out := make([]tvChartEntry, 0, len(es))
	for _, e := range es {
		x := tvChartEntry{Title: e.Title, Artist: e.Artist, Album: e.Album, DurationMS: e.DurationMS, State: e.State, Why: e.Why,
			Cover: e.Cover, Key: e.Key, Source: e.Source, Origin: e.Origin, ByName: e.ByName}
		if e.Track != nil {
			t := tvTrackFrom(*e.Track)
			x.Track = &t
		}
		out = append(out, x)
	}
	writeJSON(w, http.StatusOK, map[string]any{"name": l.Name, "synced_ms": l.SyncedMS, "entries": out, "summary": lists.Count(es),
		"about": s.listAbout(ctx, l, es, nil)})
}

// 只在浏览时返回原始位置。旧电视、接力和整单播放仍用去重后的可播队列。
func (s *Server) tvPlaylistEntries(w http.ResponseWriter, r *http.Request) {
	if !s.hasLists(w) {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()
	id := r.URL.Query().Get("id")
	l, es, ok := s.listOf(ctx, w, id)
	if !ok {
		return
	}
	from, ok := queryInt(r, "browse", 0)
	if !ok || from < 0 || from > 0 && (len(es) <= tv.MaxQueue || from >= len(es)) {
		writeError(w, 409, "moved", "列表已变化，请刷新")
		return
	}
	key, rules := s.playlistScope(r, "playlist", id, "")
	body := map[string]any{"name": l.Title(), "playlist_id": key, "listening": rules, "about": s.listAbout(ctx, l, es, nil), "total": len(es), "from": from, "entries": true}
	if rules.Remember {
		body["resume"] = s.Lists.ResumePlaylist(ctx, key, es)
	}
	if len(es) > tv.MaxQueue {
		es = es[from:min(from+windowMax, len(es))]
	}
	s.Lists.Prepare(context.WithoutCancel(ctx), es)
	body["tracks"] = tvBrowseRows(es)
	writeListJSON(w, r, len(es), body)
}

func tvBrowseRows(es []lists.Entry) []tvTrack {
	out := make([]tvTrack, 0, len(es))
	for _, e := range es {
		x := tvTrack{Title: e.Title, Artist: e.Artist, Album: e.Album, DurationMS: e.DurationMS, Cover: e.Cover}
		if e.State == lists.StateLibrary && e.Track != nil {
			x = tvTrackFrom(*e.Track)
		} else if e.State == lists.StateOnline {
			x.Online, x.Source, x.Origin = e.Key, e.Source, e.Origin
			_, _, x.ByName = online.ByName(e.Key)
		}
		x.State, x.Why = e.State, e.Why
		out = append(out, x)
	}
	return out
}
