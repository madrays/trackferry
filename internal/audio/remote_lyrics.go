package audio

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// LyricsWithRemoteTags 只在缺少同步歌词时探测原文件。读取失败或只有纯文本时保留已有歌词。
func LyricsWithRemoteTags(ctx context.Context, text, format string, size int64, open func(context.Context, string) (*http.Response, error)) string {
	if HasTimedLyrics(text) {
		return text
	}
	embedded := RemoteLyrics(ctx, format, size, open)
	if strings.TrimSpace(text) == "" || HasTimedLyrics(embedded) {
		return embedded
	}
	return text
}

// RemoteLyrics is a best-effort read of the original file's tags after a server
// returned no lyrics. An optional tag lookup must leave time for online lyrics.
func RemoteLyrics(ctx context.Context, format string, size int64, open func(context.Context, string) (*http.Response, error)) string {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	r := &tagRanges{ctx: ctx, open: open, left: 2 << 20}
	ext := strings.TrimPrefix(strings.ToLower(format), ".")
	switch ext {
	case "":
		// The lyrics endpoint may give no container information. Sniff the
		// first window, which the tag reader will reuse.
		var head [12]byte
		if _, err := r.ReadAt(head[:], 0); err != nil {
			return ""
		}
		ext = strings.TrimPrefix(SniffExt(head[:], "", ""), ".")
		if off := ID3Size(head[:]); off > 0 {
			var magic [4]byte
			if _, err := r.ReadAt(magic[:], off); err == nil && string(magic[:]) == "fLaC" {
				ext = "flac"
			}
		}
	case "mp4", "alac", "mov":
		ext = "m4a"
	case "mp3", "aac", "wav", "flac", "m4a", "ogg", "opus", "oga":
	default:
		return ""
	}
	if size <= 0 {
		size = 1 << 40 // a seek bound only; the server still decides where EOF is
	}
	text, _ := ReadLyrics(io.NewSectionReader(r, 0, size), "."+ext, size)
	if len(text) > 512<<10 {
		return ""
	}
	return strings.TrimSpace(strings.TrimPrefix(text, "\ufeff"))
}

// tagRanges reads a few bounded windows from the original audio. A server
// ignoring Range can still supply the header, never a false seek into audio.
type tagRanges struct {
	ctx            context.Context
	open           func(context.Context, string) (*http.Response, error)
	left, requests int
	start, end     int64
	buf            []byte
}

func (r *tagRanges) ReadAt(p []byte, off int64) (int, error) {
	n := 0
	for n < len(p) {
		pos := off + int64(n)
		if i := pos - r.start; i >= 0 && i < int64(len(r.buf)) {
			n += copy(p[n:], r.buf[i:])
			continue
		}
		if r.end > 0 && pos >= r.end || r.requests >= 4 || r.left <= 0 || r.ctx.Err() != nil {
			return n, io.EOF
		}
		r.requests++
		count := min(r.left, max(32<<10, len(p)-n))
		rng := fmt.Sprintf("bytes=%d-%d", pos, pos+int64(count)-1)
		resp, err := r.open(r.ctx, rng)
		if err != nil {
			return n, err
		}
		header := resp.StatusCode == http.StatusOK && pos == 0
		partial := resp.StatusCode == http.StatusPartialContent && strings.HasPrefix(resp.Header.Get("Content-Range"), fmt.Sprintf("bytes %d-", pos))
		if !header && !partial {
			resp.Body.Close()
			return n, io.EOF
		}
		r.buf, err = io.ReadAll(io.LimitReader(resp.Body, int64(count)))
		resp.Body.Close()
		if err != nil || len(r.buf) == 0 {
			return n, io.EOF
		}
		// 已知到达文件末尾时，损坏的短标签也不再发出越界请求。
		end := pos + int64(len(r.buf))
		if header && len(r.buf) < count || partial && strings.HasSuffix(resp.Header.Get("Content-Range"), fmt.Sprintf("/%d", end)) {
			r.end = end
		}
		r.left -= len(r.buf)
		r.start = pos
	}
	return n, nil
}
