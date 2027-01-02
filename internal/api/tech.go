package api

import (
	"context"
	"fmt"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/library"
	"trackferry/internal/online"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/subsonic"
)

// techView is what a song really plays as, said the same way on every screen.
type techView struct {
	online.Tech
	Tier  string `json:"tier"`  // hires | lossless | high | standard | ""
	Label string `json:"label"` // "FLAC 24bit 96kHz", "MP3 320k"
	Known bool   `json:"known"` // read from the audio; false: only the format is known
	// From is the original's label when playing a converted copy.
	CanPush        *bool  `json:"can_push,omitempty"`
	Compatibility  bool   `json:"compatibility,omitempty"`
	From           string `json:"from,omitempty"`
	OriginalFormat string `json:"original_format,omitempty"`
	DTS            bool   `json:"dts,omitempty"`
	Cue            bool   `json:"cue,omitempty"`
	STRM           bool   `json:"strm,omitempty"`
	OriginalOnly   bool   `json:"original_only,omitempty"`
	MissingTailMS  int64  `json:"missing_tail_ms,omitempty"`
	// Where a library song is kept: folder | feiniu | server; Brand is the server's software.
	Origin     string `json:"origin,omitempty"`
	OriginName string `json:"origin_name,omitempty"`
	Brand      string `json:"brand,omitempty"`
	// Upstream 表示 Subsonic 服务器条目的来源分类标识。
	Upstream string `json:"upstream,omitempty"`
	// Source 是在线歌实际从哪个音源放的：按键要的那家关着、换了别家代放时才写。
	Source string `json:"source,omitempty"`
}

// keptIn says where a library song is kept, for the page to name its source.
func (s *Server) keptIn(v *techView, t store.TrackRow) {
	switch srv := s.Library.ServerOf(t.Path); {
	case !t.Remote():
		v.Origin, v.OriginName = "folder", "音乐文件夹"
	case srv == nil:
	case srv.Kind() == library.KindFeiniu:
		v.Origin, v.OriginName = "feiniu", srv.Name()
	default:
		v.Origin, v.OriginName, v.Brand = "server", srv.Name(), srv.Kind()
	}
}

func viewOf(t online.Tech, known bool) techView {
	v := techView{Tech: t, Known: known}
	f := strings.ToUpper(t.Format)
	switch {
	case audio.Lossless(t.Format):
		v.Tier = "lossless"
		if t.Bits > 16 || t.SampleRate > 48000 {
			v.Tier = "hires"
		}
		v.Label = f
		if t.Bits > 0 {
			v.Label += fmt.Sprintf(" %dbit", t.Bits)
		}
		if t.SampleRate > 0 {
			v.Label += " " + strings.TrimSuffix(strconv.FormatFloat(float64(t.SampleRate)/1000, 'f', 1, 64), ".0") + "kHz"
		}
	case t.Kbps > 0:
		v.Tier = "standard"
		if t.Kbps >= 256 {
			v.Tier = "high"
		}
		v.Label = fmt.Sprintf("%s %dk", f, t.Kbps)
	default:
		v.Label = f
	}
	return v
}

// tech says what a song plays as: ?track=<id> for the library, ?online=<key> for an online song.
func (s *Server) tech(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	if id, err := strconv.ParseInt(q.Get("track"), 10, 64); err == nil && id > 0 {
		t, ok := s.Library.Track(id)
		if !ok {
			writeError(w, http.StatusNotFound, "no_track", "曲库里没有这首歌了")
			return
		}
		v := s.trackTech(t)
		gain := v.ReplayGain
		v.OriginalOnly = s.Library.OriginalOnly(t.Path) && (s.Stream == nil || !s.Stream.FFmpeg())
		// ?kbps: what a browser that asked for that rate plays, once the copy is made.
		kbps, _ := strconv.Atoi(q.Get("kbps"))
		aac := q.Get("codec") == "aac"
		if v.OriginalFormat != "" && localRate(t, q, kbps, false) == 0 && s.Library.DTSAvailable(t) {
			src := t.Cue.Source
			tt := online.Tech{Format: v.OriginalFormat, SampleRate: src.Rate}
			if t.Cue.Version != "" && t.DurationMS > 0 {
				tt.Kbps = int(src.Size * 8 / (t.DurationMS + t.Cue.MissingMS))
			}
			v = viewOf(tt, t.Cue.Version != "")
			v.DTS, v.OriginalFormat = true, tt.Format
		} else if plainWMA(t) || stream.NeedsCopy(t) {
			if q.Get("kbps") == "" {
				kbps, _, _ = parseClientQuality(q.Get("quality"))
			}
			if plainWMA(t) {
				kbps = wmaMP3Rate(q.Get("wma"), kbps, true)
			} else if q.Has("originals") || q.Has("quality") || kbps > 0 {
				kbps = localRate(t, q, kbps, false)
			}
			if kbps > 0 && s.Stream != nil && s.Stream.HasAt(t.Path, kbps, false) {
				converted := viewOf(online.Tech{Format: "mp3", Kbps: kbps}, true)
				converted.From, converted.STRM = v.Label, v.STRM
				v = converted
			}
		} else if kbps > 0 && s.smaller(t, kbps) && s.Stream.HasAt(t.Path, kbps, aac) {
			made := onlineTech(kbps, 44100)
			if aac && s.Stream.AAC() {
				made.Format = "aac"
			}
			c := viewOf(made, true)
			c.STRM = v.STRM
			c.From = v.Label
			if c.From == "" {
				c.From = "原文件"
			}
			v = c
		}
		if q.Get("gain") == "1" && t.Remote() && t.Cue == nil {
			if provider, ok := s.Library.ServerOf(t.Path).(interface {
				Gain(context.Context, string) audio.ReplayGain
			}); ok {
				ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
				defer cancel()
				gain = provider.Gain(ctx, t.GUID)
			}
		}
		v.ReplayGain = gain
		v.Compatibility = stream.NeedsCopy(t)
		v.CanPush = new(s.Library.Snapshot().PushError(t.ID, s.Stream.PushError) == nil)
		s.keptIn(&v, t)
		writeJSON(w, http.StatusOK, v)
		return
	}
	key := q.Get("online")
	if key == "" || len(key) > 512 {
		writeError(w, http.StatusBadRequest, "bad_request", "要 track 或 online")
		return
	}
	// 别家代放的：按实际放的那一份说来源和规格。
	played, playedOrigin := "", ""
	if c, ok := s.Router.Online.PlayedAs(key); ok {
		key, played, playedOrigin = c.Source+":"+c.ID, c.Source, c.Origin
	}
	candTech, upstream, hasCand := s.Router.Online.CandidateMeta(key)
	if upstream == "" {
		upstream = playedOrigin
	}
	if upstream == "" {
		if source, id, ok := strings.Cut(key, ":"); ok && strings.HasPrefix(source, subsonic.Prefix) {
			if s.Subsonic != nil {
				upstream = s.Subsonic.ResolveIDOrigin(source, id)
			} else {
				upstream = subsonic.ResolveIDOrigin("", id)
			}
		}
	}
	if t, ok := s.Router.Online.TechOf(key); ok {
		v := viewOf(t, true)
		v.Upstream, v.Source = upstream, played
		writeJSON(w, http.StatusOK, v)
		return
	}
	if source, id, ok := strings.Cut(key, ":"); ok && s.Cache != nil {
		if t, ok := s.Cache.Tech(source, id); ok {
			v := viewOf(t, true)
			v.Upstream, v.Source = upstream, played
			writeJSON(w, http.StatusOK, v)
			return
		}
	}
	if hasCand && candTech.Format != "" {
		v := viewOf(candTech, candTech.Kbps > 0 || candTech.SampleRate > 0)
		v.Upstream, v.Source = upstream, played
		writeJSON(w, http.StatusOK, v)
		return
	}
	v := viewOf(online.Tech{Format: "mp3"}, false)
	v.Upstream, v.Source = upstream, played
	writeJSON(w, http.StatusOK, v)
}

func (s *Server) trackTech(t store.TrackRow) techView {
	tt := online.Tech{Format: t.Format, SampleRate: t.SampleRate, Bits: t.Bits}
	if t.Cue != nil && t.Cue.Local == nil {
		tt.Kbps = 320
		v := viewOf(tt, t.Cue.Version != "")
		src := t.Cue.Source
		v.Cue, v.DTS, v.MissingTailMS = !src.DTS, src.DTS, t.Cue.MissingMS
		if src.DTS {
			v.OriginalFormat = t.Cue.OriginalFormat()
			v.From = "DTS"
			v.Label += " · DTS 转码"
		} else {
			v.From = viewOf(online.Tech{Format: src.Format, SampleRate: src.Rate, Bits: src.Bits}, true).Label
			v.Label += " · CUE 仅转码"
			v.From = strings.TrimSpace(v.From + " 整轨")
		}
		if t.Cue.MissingMS > 0 {
			v.Label += fmt.Sprintf(" · 结尾缺约 %.1f 秒", float64(t.Cue.MissingMS)/1000)
		}
		return v
	}
	if !t.Remote() && t.Cue == nil && !strings.HasPrefix(t.Path, library.RemotePrefix) {
		// The folder's own file: read its frames for the real bit rate.
		ext := strings.ToLower(filepath.Ext(t.Path))
		if ext == ".strm" && (t.Format == "wma" || stream.NeedsCopy(t)) {
			// 换版本也会直接使用这里的规格。指向文件的后缀只能提示目标格式。
			return techView{Tech: tt, STRM: true, Label: "STRM · " + strings.ToUpper(t.Format)}
		}
		if !filepath.IsLocal(filepath.FromSlash(t.Path)) {
			return viewOf(tt, false)
		}
		if m, err := audio.ReadFile(s.Library.File(t.Path), ext); err == nil {
			tt.ReplayGain = m.ReplayGain
			tt.Kbps = m.Kbps
			if m.SampleRate > 0 {
				tt.SampleRate = m.SampleRate
			}
		}
	}
	if tt.Kbps == 0 && t.Size > 0 && t.DurationMS > 0 {
		tt.Kbps = int(t.Size * 8 / t.DurationMS) // the file's size over its length
	}
	if audio.Lossless(t.Format) {
		return viewOf(tt, t.Bits > 0 && t.SampleRate > 0)
	}
	return viewOf(tt, tt.Kbps > 0)
}

func onlineTech(kbps, rate int) online.Tech {
	return online.Tech{Format: "mp3", Kbps: kbps, SampleRate: rate, Bits: 16}
}
