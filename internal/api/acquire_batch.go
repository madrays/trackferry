package api

import (
	"net/http"
	"strings"

	"trackferry/internal/acquire"
	"trackferry/internal/lists"
)

func (s *Server) acquireBatch(w http.ResponseWriter, r *http.Request) {
	if s.Acquire == nil {
		writeError(w, http.StatusNotFound, "no_acquire", "转存服务未启用")
		return
	}
	device, _ := r.Context().Value(tvDeviceKey{}).(string)
	if r.Method == http.MethodGet {
		if b, ok := s.Acquire.Batch(r.PathValue("id"), device); ok {
			writeJSON(w, http.StatusOK, b)
		} else {
			writeError(w, http.StatusNotFound, "batch_expired", "进度已失效，请重新核对曲库")
		}
		return
	}
	var req struct {
		Playlist string            `json:"playlist_id"`
		Missing  bool              `json:"missing"`
		Songs    []acquire.SongReq `json:"songs"`
	}
	if !readJSONLimit(w, r, &req, 2<<20) {
		return
	}
	source := acquire.Batch{Name: "所选歌曲"}
	switch {
	case req.Playlist != "" && !req.Missing && req.Songs == nil:
		if !s.hasLists(w) {
			return
		}
		list, entries, ok := s.listOf(r.Context(), w, req.Playlist)
		if !ok {
			return
		}
		source.Name = list.Name
		for _, e := range entries {
			switch {
			case e.State == lists.StateLibrary:
				source.Existing++
			case e.Why != "" || e.State == lists.StateMissing && strings.HasPrefix(e.Ref, "lib:"):
				source.Skipped++
			default:
				req.Songs = append(req.Songs, acquire.SongReq{Key: e.Key, Title: e.Title, Artist: e.Artist, Album: e.Album})
			}
		}
	case req.Missing && req.Playlist == "" && req.Songs == nil:
		if device != "" {
			writeError(w, http.StatusForbidden, "forbidden", "电视不能读取全局缺歌清单")
			return
		}
		songs, ok := s.missing(w, r)
		if !ok {
			return
		}
		source.Name = "缺歌清单"
		for _, m := range songs {
			req.Songs = append(req.Songs, acquire.SongReq{Title: m.Title, Artist: m.Artist})
		}
	case req.Playlist != "" || req.Missing || len(req.Songs) == 0 || len(req.Songs) > 2000:
		writeError(w, http.StatusBadRequest, "bad_source", "请指定一张歌单、缺歌清单或 1 到 2000 首歌曲")
		return
	}
	b, err := s.Acquire.SubmitBatch(r.Context(), device, source, req.Songs)
	if err != nil {
		writeError(w, http.StatusConflict, "acquire_unavailable", err.Error())
		return
	}
	writeJSON(w, http.StatusAccepted, b)
}
