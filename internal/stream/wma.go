package stream

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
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

const wmaKeyPrefix = "wma:"

func (f WMAFile) key(rel string, kbps int, aac bool) string {
	return variantAs(fmt.Sprintf(wmaKeyPrefix+"%q:%q:%d:%d:%d", rel, f.Version, f.Size, f.Duration, f.SampleRate), kbps, aac)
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

// A key selects a source and rate, but rebuilding it can use a different
// encoder. Keep only a bounded set of digests, never an open file per song.
type wmaCopy struct {
	key    string
	kbps   int
	source WMAFile
	used   time.Time // guarded by MP3.mu

	mu   sync.Mutex
	info os.FileInfo
	tag  string
}

func (m *MP3) wmaCopy(key string, kbps int, source WMAFile) *wmaCopy {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.wma == nil {
		m.wma = make(map[string]*wmaCopy)
	}
	c := m.wma[key]
	if c == nil {
		if len(m.wma) >= 128 {
			var oldest *wmaCopy
			for _, v := range m.wma {
				if oldest == nil || v.used.Before(oldest.used) {
					oldest = v
				}
			}
			delete(m.wma, oldest.key)
		}
		c = &wmaCopy{key: key, kbps: kbps, source: source}
		m.wma[key] = c
	}
	c.used = time.Now()
	return c
}

func (c *wmaCopy) matches(fi os.FileInfo) bool {
	return c.info != nil && os.SameFile(c.info, fi) && c.info.Size() == fi.Size() && c.info.ModTime().Equal(fi.ModTime())
}

// Keep the digest across our own LRU touches, but never transfer it to a
// replacement published at the same path between Stat and Chtimes.
func (c *wmaCopy) cached(path string) (string, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	fi, err := os.Stat(path)
	if err != nil || !fi.Mode().IsRegular() || fi.Size() == 0 {
		c.info = nil
		return "", false
	}
	now := time.Now()
	if !c.matches(fi) {
		c.info = nil
	}
	if os.Chtimes(path, now, now) == nil && c.info != nil {
		if next, err := os.Stat(path); err == nil && os.SameFile(fi, next) && fi.Size() == next.Size() {
			c.info = next
		}
	}
	return path, true
}

func (c *wmaCopy) etag(f *os.File) (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	fi, err := f.Stat()
	if err != nil {
		return "", err
	}
	if !c.matches(fi) {
		// Cold cache or replacement. Read the very descriptor ServeContent
		// will use, without moving its offset or reopening the source.
		if err := c.inspect(f, fi, c.source.Duration, c.source.SampleRate == 48000); err != nil {
			return "", err
		}
	}
	return c.tag, nil
}

func (c *wmaCopy) validate(path string, allowMissingTail bool) error {
	duration := c.source.Duration
	if c.source.localPath != "" {
		// Only read the original's metadata when we actually encoded it.
		meta, _ := audio.ReadFile(c.source.localPath, ".wma")
		duration = meta.Duration
	}
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.inspect(f, fi, duration, allowMissingTail)
}

func (c *wmaCopy) inspect(f *os.File, fi os.FileInfo, duration time.Duration, allowMissingTail bool) error {
	h := sha256.New()
	io.WriteString(h, c.key+"\x00")
	r := io.TeeReader(io.NewSectionReader(f, 0, fi.Size()), h)
	if err := checkWMAConversion(r, c.kbps, duration, allowMissingTail); err != nil {
		return err
	}
	c.info, c.tag = fi, fmt.Sprintf(`"%x"`, h.Sum(nil))
	return nil
}

func (s *Server) wmaAt(ctx context.Context, rel string, open Opener, kbps int, aac bool, dst *item) (string, error) {
	file := s.wmaFile(rel)
	if file.Version == "" {
		return "", errWMAChanged
	}
	// Use the same key, but finish the server attempt before starting ffmpeg.
	// Each remaining caller can still request the fallback if another left.
	key := file.key(rel, kbps, aac)
	var mp3 *wmaCopy
	if !aac {
		mp3 = s.MP3.wmaCopy(key, kbps, file)
		if dst != nil {
			dst.wma = mp3
		}
	}
	makeCopy := func(allowMissingTail bool, fill func(context.Context, string) error) (string, error) {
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
			if mp3 != nil {
				if err := mp3.validate(tmp, allowMissingTail); err != nil {
					return err
				}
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
		path, err := makeCopy(file.SampleRate == 48000, func(job context.Context, tmp string) error {
			return s.serverMP3(job, rel, kbps, tmp)
		})
		if err == nil || errors.Is(err, errWMAChanged) || ctx.Err() != nil || !s.FFmpeg() {
			return path, err
		}
		if s.Log != nil {
			s.Log.Warn("转码　曲库服务器没转成，改用 ffmpeg", "原因", err)
		}
	}
	return makeCopy(false, func(job context.Context, tmp string) error {
		if !s.FFmpeg() {
			return ErrNoConverter
		}
		return file.encode(job, s.MP3, open, tmp, kbps, aac)
	})
}

func (f WMAFile) encode(ctx context.Context, m *MP3, open Opener, tmp string, kbps int, aac bool) error {
	if f.localPath != "" {
		return m.ffmpeg(ctx, f.localPath, nil, tmp, kbps, aac)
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
	return nil
}

// Both encoders emit untagged MPEG-1 Layer III frames at the requested
// constant bitrate. A tag, a partial last frame or a short decode is no copy.
func checkWMAConversion(src io.Reader, kbps int, duration time.Duration, allowMissingTail bool) error {
	r := bufio.NewReader(src)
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
