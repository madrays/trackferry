package api

import (
	"fmt"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"

	"trackferry/internal/audio"
	"trackferry/internal/diagnosis"
	"trackferry/internal/media"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

func plainWMA(t store.TrackRow) bool { return takeover.PlainWMA(t) }

// 返回 0 表示原件。播放时只有明确声明 wma=original 的客户端能拿原件。
// 下载和查询源文件规格默认选原件。播放兼容档和预取共用 320k MP3。
func wmaMP3Rate(mode string, kbps int, defaultOriginal bool) int {
	if !stream.Rate(kbps) && (mode == "original" || defaultOriginal && mode != "mp3") {
		return 0
	}
	return 320
}

// Keep the server row and all device URLs on the measured MP3. Native
// clients use the format of the optional original to declare their decoder.
func clientFormat(t store.TrackRow) string {
	if format := t.Cue.OriginalFormat(); format != "" {
		return format
	}
	return t.Format
}

// Local playback and offline copies share the same minimal declaration.
// Only a positively named format can select an extended original.
func localRate(t store.TrackRow, q url.Values, kbps int, download bool) int {
	if plainWMA(t) {
		if download && stream.Rate(kbps) {
			return kbps
		}
		return wmaMP3Rate(q.Get("wma"), kbps, download)
	}
	if stream.Rate(kbps) {
		return kbps
	}
	if quality := q.Get("quality"); quality != "" && quality != "original" {
		return 320
	}
	format := t.Format
	if dts := t.Cue.DTSFormat(); dts != "" {
		format = dts
	}
	if slices.Contains(strings.Split(strings.ToLower(q.Get("originals")), ","), format) {
		return 0
	}
	return 320
}

func (s *Server) serveCompatible(w http.ResponseWriter, r *http.Request, t store.TrackRow, kbps int, download bool) {
	if !t.Remote() {
		// 换文件后到下次扫描前，不能用旧的 ETag 续传或返回 304。
		fi, err := os.Stat(s.Library.File(t.Path))
		if err != nil || !fi.Mode().IsRegular() {
			writeError(w, http.StatusNotFound, "no_audio", "这首歌暂时读不到")
			return
		}
		t.Size, t.MTimeMS = fi.Size(), fi.ModTime().UnixMilli()
	}
	kbps = localRate(t, r.URL.Query(), kbps, download)
	if kbps == 0 && t.Format == "dts-wav" && !t.Remote() {
		// The native sniffers retain a 32 KiB prefix. A larger tag must
		// never turn a saved DTS-CD into apparent PCM on offline playback.
		meta, err := audio.ReadFile(s.Library.File(t.Path), ".wav")
		if err != nil || meta.DTSOffset == 0 || meta.DTSOffset > media.DTSProbeSize {
			kbps = 320
			w.Header().Set(stream.DTSFallbackHeader, "1")
		}
	}
	w.Header().Set("Accept-Ranges", "bytes")
	w.Header().Set("Cache-Control", "no-store")
	label := strings.Trim(t.Artist+" - "+t.Title, " -")
	if t.Cue != nil {
		// Default headers describe the verified MP3 until the original opens.
		var attachment string
		if download {
			setTrackDownload(w, t, 320, false)
			original := t
			original.Format = t.Cue.Source.Format
			attachment = trackAttachment(original, 0, false)
		}
		file := ""
		if kbps == 0 {
			file = t.Cue.OriginalID()
		}
		s.Stream.SongHereDTS(w, r, t.Path, label, file, attachment)
		return
	}
	// 原流代理只向上游传 Range。兼容副本要等打开成品后再判断条件请求。
	if kbps == 0 {
		etag := trackETag(t, "original", t.Format)
		w.Header().Set("ETag", etag)
		if ifNoneMatchHit(r.Header.Get("If-None-Match"), etag) {
			w.WriteHeader(http.StatusNotModified)
			return
		}
		if tag := r.Header.Get("If-Range"); tag != "" && tag != etag {
			r = r.Clone(r.Context())
			r.Header.Del("Range")
			r.Header.Del("If-Range")
		}
	}
	if download {
		setTrackDownload(w, t, kbps, false)
	}
	out := copyResponse{ResponseWriter: w}
	if kbps == 0 {
		if err := s.Stream.SongHere(out, r, t.Path, label, false); err != nil {
			writeError(out, http.StatusNotFound, "no_audio", "这首歌暂时读不到")
		}
		return
	}
	// 即便原件码率更低也需要兼容转码。失败时不能给播放器不兼容的原件。
	if err := s.Stream.SongHereAt(out, r, t.Path, label, kbps, false); err != nil {
		why := stream.ErrConversion.Error()
		if plainWMA(t) {
			why = "这首 WMA 暂时无法转成 MP3"
		} else if s.Stream.PushError(t) != nil {
			why = stream.ErrUnsupported.Error()
		}
		writeProblem(out, 502, "no_audio", why, diagnosis.Conversion(fmt.Sprintf("请求 MP3 %d kbps，兼容副本返回 HTTP 502。", kbps)))
	}
}

// 代理和文件服务可能直接写出错误状态，失败响应不能被当成可续传的附件。
type copyResponse struct {
	http.ResponseWriter
}

func (w copyResponse) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w copyResponse) WriteHeader(code int) {
	h := w.Header()
	switch code {
	case http.StatusOK, http.StatusPartialContent, http.StatusNotModified:
	default:
		h.Set("Cache-Control", "no-store")
		h.Del("ETag")
		h.Del("Accept-Ranges")
		h.Del("Content-Disposition")
		h.Del(stream.DTSFallbackHeader)
		if strings.HasPrefix(h.Get("Content-Type"), "audio/") {
			h.Del("Content-Type")
		}
	}
	w.ResponseWriter.WriteHeader(code)
}
