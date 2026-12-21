package api

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"time"

	"trackferry/internal/lists"
	"trackferry/internal/store"
)

func (s *Server) writePlaylistsBatch(w http.ResponseWriter, r *http.Request) {
	var req struct {
		IDs   []string     `json:"ids"`
		Songs []lists.Song `json:"songs"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		logErr("请求格式不对", r.URL.Path, err)
		writeError(w, http.StatusBadRequest, "bad_json", "请求格式不对，刷新页面再试")
		return
	}
	if !s.hasLists(w) {
		return
	}
	if len(req.IDs) == 0 || len(req.IDs) > 30 {
		writeError(w, http.StatusBadRequest, "bad_playlist_write", "请选择要加入的歌单")
		return
	}
	if len(req.Songs) == 0 || len(req.Songs) > store.MaxListItems {
		writeError(w, http.StatusBadRequest, "bad_playlist_write", "一次请选择 1 到 2000 首歌曲")
		return
	}
	for _, id := range req.IDs {
		if len(id) > 512 || id == "" {
			writeError(w, http.StatusBadRequest, "bad_playlist_id", "歌单标识不正确")
			return
		}
	}
	for _, sg := range req.Songs {
		if sg.Track <= 0 && strings.TrimSpace(sg.Key) == "" {
			writeError(w, http.StatusBadRequest, "bad_playlist_write", "包含无效的歌曲标识")
			return
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
	defer cancel()
	writeJSON(w, http.StatusOK, map[string]any{
		"targets": s.Lists.WritePlaylistsBatch(ctx, req.Songs, req.IDs),
	})
}
