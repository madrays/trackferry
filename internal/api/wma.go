package api

import (
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"trackferry/internal/library"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

// STRM 也可能推断出 wma。只接管音乐文件夹的实体文件和飞牛独立歌曲。
func plainWMA(t store.TrackRow) bool {
	if t.Cue != nil || t.Format != "wma" || t.StreamGUID != "" {
		return false
	}
	if t.GUID != "" {
		return t.Path == library.RemotePrefix+t.GUID
	}
	return !strings.HasPrefix(t.Path, library.RemotePrefix) && filepath.IsLocal(filepath.FromSlash(t.Path)) &&
		strings.EqualFold(filepath.Ext(t.Path), ".wma")
}

// 返回 0 表示原件。播放时只有明确声明 wma=original 的客户端能拿原件。
// 下载和查询源文件规格默认选原件。播放兼容档和预取共用 320k MP3。
func wmaMP3Rate(mode string, kbps int, defaultOriginal bool) int {
	if !stream.Rate(kbps) && (mode == "original" || defaultOriginal && mode != "mp3") {
		return 0
	}
	return 320
}

func (s *Server) serveWMA(w http.ResponseWriter, r *http.Request, t store.TrackRow, kbps int, download bool) {
	if !t.Remote() {
		// 换文件后到下次扫描前，不能用旧的 ETag 续传或返回 304。
		fi, err := os.Stat(s.Library.File(t.Path))
		if err != nil || !fi.Mode().IsRegular() {
			writeError(w, http.StatusNotFound, "no_audio", "这首歌暂时读不到")
			return
		}
		t.Size, t.MTimeMS = fi.Size(), fi.ModTime().UnixMilli()
	}
	// 指定码率下载仍按所选码率制作，与播放兼容档分开。
	if !download || !stream.Rate(kbps) {
		kbps = wmaMP3Rate(r.URL.Query().Get("wma"), kbps, download)
	}
	original := kbps == 0
	quality, codec := "original", "wma"
	if !original {
		quality, codec = strconv.Itoa(kbps), "mp3"
	}
	etag := trackETag(t, quality, codec)
	w.Header().Set("ETag", etag)
	w.Header().Set("Accept-Ranges", "bytes")
	w.Header().Set("Cache-Control", "no-store")
	// MP3 由文件服务在成功打开转码结果后做条件请求校验。
	if original && ifNoneMatchHit(r.Header.Get("If-None-Match"), etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	// 原流代理只向上游传 Range。换了表示或码率，旧偏移不能用于新文件。
	if tag := r.Header.Get("If-Range"); tag != "" && tag != etag {
		r = r.Clone(r.Context())
		r.Header.Del("Range")
		r.Header.Del("If-Range")
	}
	if download {
		setTrackDownload(w, t, kbps, false)
	}
	label := strings.Trim(t.Artist+" - "+t.Title, " -")
	out := wmaResponse{ResponseWriter: w}
	if original {
		if err := s.Stream.SongHere(out, r, t.Path, label, false); err != nil {
			writeError(out, http.StatusNotFound, "no_audio", "这首歌暂时读不到")
		}
		return
	}
	// 即便原件码率更低也需要兼容转码。失败时不能让播放器收到 WMA 字节。
	if err := s.Stream.SongHereAt(out, r, t.Path, label, kbps, false); err != nil {
		writeError(out, http.StatusBadGateway, "no_audio", "这首 WMA 暂时无法转成 MP3")
	}
}

// 代理和文件服务可能直接写出错误状态，失败响应不能被当成可续传的附件。
type wmaResponse struct {
	http.ResponseWriter
}

func (w wmaResponse) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w wmaResponse) WriteHeader(code int) {
	h := w.Header()
	switch code {
	case http.StatusOK, http.StatusPartialContent, http.StatusNotModified:
	default:
		h.Set("Cache-Control", "no-store")
		h.Del("ETag")
		h.Del("Accept-Ranges")
		h.Del("Content-Disposition")
		if strings.HasPrefix(h.Get("Content-Type"), "audio/") {
			h.Del("Content-Type")
		}
	}
	w.ResponseWriter.WriteHeader(code)
}
