package stream

import (
	"bufio"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"trackferry/internal/audio"
)

// WMAFile is the identity and original specification of a library file.
type WMAFile struct {
	Version    string
	Size       int64
	Duration   time.Duration
	SampleRate int
	localPath  string
}

func (s *Server) wmaFile(rel string) WMAFile {
	if !s.remote(rel) {
		p, err := s.localPath(rel)
		if err != nil || !strings.EqualFold(filepath.Ext(p), ".wma") {
			return WMAFile{}
		}
		fi, err := os.Stat(p)
		if err != nil || !fi.Mode().IsRegular() {
			return WMAFile{}
		}
		// An extra folder can move without changing the song's library path.
		return WMAFile{Version: fmt.Sprintf("local:%q:%d", p, fi.ModTime().UnixNano()), Size: fi.Size(), localPath: p}
	}
	if s.WMAFile != nil {
		return s.WMAFile(rel)
	}
	// A standalone opener has no account or file metadata. Never share
	// its entries with a different server using the same cache directory.
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.wmaScope == "" {
		s.wmaScope = rand.Text()
	}
	return WMAFile{Version: s.wmaScope}
}

func (f WMAFile) key(rel string, kbps int, aac bool) string {
	return variantAs(fmt.Sprintf("wma:%q:%q:%d:%d:%d", rel, f.Version, f.Size, f.Duration, f.SampleRate), kbps, aac)
}

func (s *Server) hasWMA(rel string, kbps int, aac bool) bool {
	file := s.wmaFile(rel)
	if file.Version == "" {
		return false
	}
	_, ok := s.MP3.Cached(file.key(rel, kbps, aac))
	return ok
}

var errWMAChanged = errors.New("WMA 来源已变化，请重新取歌")

func (s *Server) wmaAt(ctx context.Context, rel string, open Opener, kbps int, aac bool) (string, error) {
	file := s.wmaFile(rel)
	if file.Version == "" {
		return "", errWMAChanged
	}
	// Use the same key, but finish the server attempt before starting ffmpeg.
	// Each remaining caller can still request the fallback if another left.
	key := file.key(rel, kbps, aac)
	makeCopy := func(fill func(context.Context, string) error) (string, error) {
		if err := ctx.Err(); err != nil {
			return "", err
		}
		path, err := s.MP3.Make(ctx, key, func(job context.Context, tmp string) error {
			if file != s.wmaFile(rel) {
				return errWMAChanged
			}
			if err := fill(job, tmp); err != nil {
				return err
			}
			if file != s.wmaFile(rel) {
				return errWMAChanged
			}
			return job.Err()
		}, nil)
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		if file != s.wmaFile(rel) {
			return "", errWMAChanged
		}
		return path, err
	}
	if file.localPath == "" && !aac && s.Transcode != nil && (s.OriginalOnly == nil || !s.OriginalOnly(rel)) {
		path, err := makeCopy(func(job context.Context, tmp string) error {
			if err := s.serverMP3(job, rel, kbps, tmp); err != nil {
				return err
			}
			return checkWMAConversion(tmp, kbps, file.Duration, file.SampleRate == 48000)
		})
		if err == nil || errors.Is(err, errWMAChanged) || ctx.Err() != nil || !s.FFmpeg() {
			return path, err
		}
		if s.Log != nil {
			s.Log.Warn("转码　曲库服务器没转成，改用 ffmpeg", "原因", err)
		}
	}
	return makeCopy(func(job context.Context, tmp string) error {
		if !s.FFmpeg() {
			return ErrNoConverter
		}
		return file.encode(job, s.MP3, open, tmp, kbps, aac)
	})
}

func (f WMAFile) encode(ctx context.Context, m *MP3, open Opener, tmp string, kbps int, aac bool) error {
	if f.localPath != "" {
		if err := m.ffmpeg(ctx, f.localPath, nil, tmp, kbps, aac); err != nil || aac {
			return err
		}
		// Only read metadata on a cache miss. Even without a duration,
		// the result must consist of complete MP3 frames at this rate.
		meta, _ := audio.ReadFile(f.localPath, ".wma")
		return checkWMAConversion(tmp, kbps, meta.Duration, false)
	}
	resp, err := open(ctx, "")
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
		return fmt.Errorf("source answered %d", resp.StatusCode)
	}
	if resp.ContentLength > 0 && f.Size > 0 && resp.ContentLength != f.Size {
		return io.ErrUnexpectedEOF
	}
	size := max(resp.ContentLength, f.Size)
	if ranges := resp.Header.Values("Content-Range"); resp.StatusCode == http.StatusPartialContent || len(ranges) > 0 {
		if size <= 0 || len(ranges) != 1 || !strings.EqualFold(ranges[0], fmt.Sprintf("bytes 0-%d/%d", size-1, size)) {
			return io.ErrUnexpectedEOF
		}
	}
	var in io.Reader = resp.Body
	if size > 0 {
		in = io.LimitReader(resp.Body, size+1)
	}
	if err := m.ffmpegWithCloser(ctx, "-", in, resp.Body, tmp, kbps, aac); err != nil {
		return err
	}
	if limited, ok := in.(*io.LimitedReader); ok && limited.N != 1 {
		return io.ErrUnexpectedEOF
	}
	if !aac {
		return checkWMAConversion(tmp, kbps, f.Duration, false)
	}
	return nil
}

// Both encoders emit untagged MPEG-1 Layer III frames at the requested
// constant bitrate. A tag, a partial last frame or a short decode is no copy.
func checkWMAConversion(path string, kbps int, duration time.Duration, allowMissingTail bool) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	r := bufio.NewReader(f)
	rate, frames := 0, int64(0)
	for {
		head, err := r.Peek(4)
		if err == io.EOF && len(head) == 0 && frames > 0 {
			break
		}
		n := mp3Frame(head)
		if n == 0 || head[1]>>3&3 != 3 {
			return errors.New("WMA 转码没有完整的 MP3 帧")
		}
		hz := [...]int{44100, 48000, 32000}[head[2]>>2&3]
		if rate != 0 && hz != rate || n != 144000*kbps/hz+int(head[2]>>1&1) {
			return errors.New("WMA 转码的 MP3 规格不符")
		}
		if _, err := r.Discard(n); err != nil {
			return io.ErrUnexpectedEOF
		}
		rate, frames = hz, frames+1
	}
	if duration > 0 {
		gap := duration - time.Duration(frames*1152)*time.Second/time.Duration(rate)
		// The library server also checks its reported missing final piece.
		if gap.Abs() > 250*time.Millisecond && !(allowMissingTail && rate == 48000 && gap > 0 && gap <= 2350*time.Millisecond) {
			return errors.New("WMA 转码时长与原件不符")
		}
	}
	return nil
}
