package stream

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/media"
)

const mediaOpenTimeout = 90 * time.Second

// ResumeWait is the extra time a speaker may need to rebuild an evicted song.
func (h *Handle) ResumeWait() time.Duration {
	if h.it != nil && h.it.media != nil {
		return mediaOpenTimeout
	}
	return 0
}

// A non-nil representation owns every request for this song, including
// transcoding failures. Never fall through to the physical file or Remote.
func (s *Server) representation(rel string) *media.Representation {
	if s.Media == nil {
		return nil
	}
	return s.Media(rel)
}

func mediaItem(m *media.Representation, label string) *item {
	ext := "." + m.Format
	return &item{h: &Handle{Label: label, Duration: m.Duration}, media: m, ctype: audioTypes[ext], name: "track" + ext}
}

// Prepare the track before handing out a token. A later request can reopen
// the same version after eviction, without keeping a descriptor per token.
func (s *Server) registerMedia(ctx context.Context, m *media.Representation, label string) (*Handle, error) {
	if err := s.Ready(); err != nil {
		return nil, err
	}
	m, err := m.Ready(ctx)
	if err != nil {
		return nil, err
	}
	f, err := m.Open(ctx)
	if err != nil {
		return nil, err
	}
	f.Close()
	return s.register(mediaItem(m, label), "."+m.Format)
}

// DTSFallbackHeader marks a playable MP3 that must not be saved as an
// explicitly requested DTS original. Ordinary MP3 tracks have no marker.
const DTSFallbackHeader = "X-TrackFerry-DTS-Fallback"

// SongHereDTS never falls through to an ordinary remote opener, even when
// a scan replaces the row between negotiation and delivery.
func (s *Server) SongHereDTS(w http.ResponseWriter, r *http.Request, rel, label, file, attachment string) {
	m := s.representation(rel)
	if m == nil {
		w.Header().Del("Content-Disposition")
		http.Error(w, "这首歌已更新，请重新取歌", http.StatusBadGateway)
		return
	}
	it := mediaItem(m, label)
	it.dtsFile, it.dtsAttachment = file, attachment
	s.heard(w, r, it, rel)
}

func (s *Server) serveMedia(w http.ResponseWriter, r *http.Request, it *item) {
	ctx := r.Context()
	if it.preload {
		ctx = media.Preload(ctx)
	}
	m, err := it.media.Ready(ctx)
	var f media.Reader
	if err == nil && it.dtsFile != "" && m.DTS != nil && it.dtsFile == m.DTS.File {
		if original, tag, openErr := m.DTS.Open(ctx); openErr == nil {
			defer original.Close()
			w.Header().Set("ETag", tag)
			w.Header().Set("Content-Type", audio.OriginalType(m.DTS.Format))
			if it.dtsAttachment != "" {
				w.Header().Set("Content-Disposition", it.dtsAttachment)
			}
			http.ServeContent(w, r, it.name, time.Time{}, io.NewSectionReader(original, 0, m.DTS.Size))
			return
		}
		// Only the already verified MP3 may replace an unavailable original.
	}
	if err == nil {
		f, err = m.Open(ctx)
	}
	if err != nil {
		w.Header().Del("Content-Disposition")
		w.Header().Del("ETag")
		w.Header().Del("Content-Type")
		w.Header().Del("Accept-Ranges")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusBadGateway)
		reason := "暂时取不到这首单曲，请稍后再试"
		if errors.Is(err, media.ErrCueLength) {
			reason = media.ErrCueLength.Error()
		}
		json.NewEncoder(w).Encode(map[string]string{"error": "no_audio", "message": reason})
		return
	}
	defer f.Close()
	if it.dtsFile != "" {
		w.Header().Set(DTSFallbackHeader, "1")
	}
	w.Header().Set("ETag", m.ETag(it.head, it.off))
	http.ServeContent(w, r, it.name, time.Time{}, m.View(f, it.head, it.off))
}

func (it *item) mediaSource(ctx context.Context, from, end int64) (io.ReadCloser, int64, error) {
	m := it.media
	if from < 0 || from > m.Size {
		return nil, 0, errors.New("invalid song offset")
	}
	f, err := m.Open(ctx)
	if err != nil {
		return nil, 0, err
	}
	n := m.Size - from
	if end >= from && end < m.Size {
		n = end - from + 1
	}
	return struct {
		io.Reader
		io.Closer
	}{io.NewSectionReader(f, from, n), f}, m.Size, nil
}
