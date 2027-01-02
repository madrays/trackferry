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
	"trackferry/internal/media"
	"trackferry/internal/store"
)

// NeedsCopy identifies the new formats independently of the client's quality
// setting. An ALAC in an existing M4A retains its original behavior.
func NeedsCopy(t store.TrackRow) bool {
	path := t.Path
	if t.Remote() {
		path = t.FilePath
	}
	return t.Cue == nil && audio.CompatibilityFile(t.Format, path)
}

var (
	ErrPending     = errors.New("这首还在准备音箱版，可以先在手机、电视或电脑上听")
	ErrUnsupported = errors.New("这台服务器还不能转这种格式，请安装 ffmpeg 或换用带 ffmpeg 的镜像")
	ErrConversion  = errors.New("这首暂时转不成 MP3，请稍后再试")
)

// PushError is the common admission check for speakers, stereo and casting.
// It does not start a conversion, fetch a remote file or change the queue.
func (s *Server) PushError(t store.TrackRow) error {
	if t.Cue != nil && t.Cue.Local == nil {
		if t.Cue.Version == "" || t.Cue.CacheID == "" || t.Size <= 0 {
			return ErrPending
		}
		if s != nil && s.Media != nil {
			if m := s.Media(t.Path); m == nil || m.Size <= 0 || m.Prepare != nil || m.Version != t.Cue.Version {
				return ErrPending
			}
		}
	}
	if !NeedsCopy(t) {
		return nil
	}
	if s == nil || s.MP3 == nil {
		return ErrUnsupported
	}
	if s.FFmpeg() || t.Remote() && s.Transcode != nil && (s.OriginalOnly == nil || !s.OriginalOnly(t.Path)) {
		return nil
	}
	return ErrUnsupported
}

// OriginalFile is the identity and original specification of a library file.
type OriginalFile struct {
	Version    string
	Size       int64
	Duration   time.Duration
	SampleRate int
	localPath  string
	Format     string
	ServerTags bool // standard media servers can return tagged or variable-rate MP3
	Pointer    bool
}

func (s *Server) originalFile(rel string) OriginalFile {
	if !s.remote(rel) {
		it, ext, err := s.file(rel, "")
		if err != nil || ext != ".wma" && audio.ExtendedFormat(ext) == "" {
			return OriginalFile{}
		}
		f := OriginalFile{localPath: it.path, Format: strings.TrimPrefix(ext, "."), Pointer: strings.EqualFold(filepath.Ext(rel), ".strm")}
		if f.Pointer {
			f.Version, err = s.localKey(rel)
			if err != nil {
				return OriginalFile{}
			}
			return f
		}
		fi, err := os.Stat(it.path)
		if err != nil || !fi.Mode().IsRegular() {
			return OriginalFile{}
		}
		f.Version = fmt.Sprintf("local:%q:%d", it.path, fi.ModTime().UnixNano())
		f.Size = fi.Size()
		return f
	}
	if s.OriginalFile != nil {
		return s.OriginalFile(rel)
	}
	// A standalone opener has no account or file metadata. Never share
	// its entries with a different server using the same cache directory.
	_, ext := s.Remote(rel)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.copyScope == "" {
		s.copyScope = rand.Text()
	}
	return OriginalFile{Version: s.copyScope, Format: strings.TrimPrefix(ext, ".")}
}

const copyKeyPrefix = "wma:" // keep existing cache identities

func (f OriginalFile) key(rel string, kbps int, aac bool) string {
	return variantAs(fmt.Sprintf(copyKeyPrefix+"%q:%q:%d:%d:%d", rel, f.Version, f.Size, f.Duration, f.SampleRate), kbps, aac)
}

func (s *Server) hasCopy(rel string, kbps int, aac bool) bool {
	file := s.originalFile(rel)
	if file.Version == "" {
		return false
	}
	_, ok := s.MP3.Cached(file.key(rel, kbps, aac))
	return ok
}

var errOriginalChanged = errors.New("歌曲来源已变化，请重新取歌")

// A key selects a source and rate, but rebuilding it can use a different
// encoder. Keep only a bounded set of digests, never an open file per song.
type compatCopy struct {
	key    string
	kbps   int
	source OriginalFile
	used   time.Time // guarded by MP3.mu

	mu       sync.Mutex
	info     os.FileInfo
	tag      string
	duration time.Duration
}

func (m *MP3) compatCopy(key string, kbps int, source OriginalFile) *compatCopy {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.copies == nil {
		m.copies = make(map[string]*compatCopy)
	}
	c := m.copies[key]
	if c == nil {
		if len(m.copies) >= 128 {
			var oldest *compatCopy
			for _, v := range m.copies {
				if oldest == nil || v.used.Before(oldest.used) {
					oldest = v
				}
			}
			delete(m.copies, oldest.key)
		}
		c = &compatCopy{key: key, kbps: kbps, source: source}
		m.copies[key] = c
	}
	c.used = time.Now()
	return c
}

func (c *compatCopy) matches(fi os.FileInfo) bool {
	return c.info != nil && os.SameFile(c.info, fi) && c.info.Size() == fi.Size() && c.info.ModTime().Equal(fi.ModTime())
}

// Keep the digest across our own LRU touches, but never transfer it to a
// replacement published at the same path between Stat and Chtimes.
func (c *compatCopy) cached(path string) (string, bool) {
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

func (c *compatCopy) etag(f *os.File) (string, error) {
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

func (c *compatCopy) validate(path string, allowMissingTail bool) error {
	duration := c.source.Duration
	if c.source.localPath != "" && c.source.Format == "wma" {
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

func (c *compatCopy) inspect(f *os.File, fi os.FileInfo, duration time.Duration, allowMissingTail bool) error {
	h := sha256.New()
	io.WriteString(h, c.key+"\x00")
	r := io.TeeReader(io.NewSectionReader(f, 0, fi.Size()), h)
	if c.kbps == 0 {
		if fi.Size() != c.source.Size {
			return io.ErrUnexpectedEOF
		}
		if err := media.CheckDTS(f, fi.Size(), c.source.Format == "dts-wav", duration); err != nil {
			return err
		}
		if n, err := io.Copy(io.Discard, r); err != nil || n != fi.Size() {
			return io.ErrUnexpectedEOF
		}
	} else {
		measured, err := checkConversion(r, c.kbps, duration, allowMissingTail, c.source)
		if err != nil {
			return err
		}
		c.duration = measured
	}
	c.info, c.tag = fi, fmt.Sprintf(`"%x"`, h.Sum(nil))
	return nil
}

func (s *Server) compatAt(ctx context.Context, rel string, open Opener, kbps int, aac bool, dst *item) (string, error) {
	file := s.originalFile(rel)
	if file.Version == "" {
		return "", errOriginalChanged
	}
	// Use the same key, but finish the server attempt before starting ffmpeg.
	// Each remaining caller can still request the fallback if another left.
	key := file.key(rel, kbps, aac)
	var mp3 *compatCopy
	if !aac {
		mp3 = s.MP3.compatCopy(key, kbps, file)
		if dst != nil {
			dst.compat = mp3
		}
	}
	makeCopy := func(allowMissingTail bool, fill func(context.Context, string) error) (string, error) {
		if err := ctx.Err(); err != nil {
			return "", err
		}
		path, err := s.MP3.Make(ctx, key, func(job context.Context, tmp string) error {
			if file != s.originalFile(rel) {
				return errOriginalChanged
			}
			if err := fill(job, tmp); err != nil {
				return err
			}
			if mp3 != nil {
				if err := mp3.validate(tmp, allowMissingTail); err != nil {
					return err
				}
			}
			if file != s.originalFile(rel) {
				return errOriginalChanged
			}
			return job.Err()
		}, nil)
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		if file != s.originalFile(rel) {
			return "", errOriginalChanged
		}
		return path, err
	}
	if !file.Pointer && file.localPath == "" && !aac && s.Transcode != nil && (s.OriginalOnly == nil || !s.OriginalOnly(rel)) {
		path, err := makeCopy(file.SampleRate == 48000, func(job context.Context, tmp string) error {
			if media.Preloading(ctx) {
				job = media.Preload(job)
			}
			return s.serverMP3(job, rel, kbps, tmp)
		})
		if err == nil || errors.Is(err, errOriginalChanged) || ctx.Err() != nil || !s.FFmpeg() {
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

func (f OriginalFile) encode(ctx context.Context, m *MP3, open Opener, tmp string, kbps int, aac bool) error {
	if f.localPath != "" && audio.ExtendedFormat(f.Format) != "" {
		return m.encodeMusic(ctx, f.localPath, nil, 0, tmp, kbps, aac)
	}
	if f.localPath != "" {
		return m.ffmpeg(ctx, f.localPath, nil, tmp, kbps, aac)
	}
	if open == nil {
		return ErrNoConverter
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
	if audio.ExtendedFormat(f.Format) != "" {
		return m.encodeMusic(ctx, "", resp.Body, size, tmp, kbps, aac)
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

// Feiniu and local encoders produce untagged constant-rate frames. Other
// media servers may prepend ID3. Every frame still has to be complete.
func checkConversion(src io.Reader, kbps int, duration time.Duration, allowMissingTail bool, source OriginalFile) (time.Duration, error) {
	r := bufio.NewReader(src)
	if source.ServerTags {
		if h, err := r.Peek(10); err == nil {
			if n := audio.ID3Size(h); n > 0 {
				if n > 8<<20 {
					return 0, io.ErrUnexpectedEOF
				}
				if _, err := r.Discard(int(n)); err != nil {
					return 0, err
				}
			}
		}
	}
	rate, frames := 0, int64(0)
	for {
		head, err := r.Peek(4)
		if err == io.EOF && len(head) == 0 && frames > 0 {
			break
		}
		n := mp3Frame(head)
		if n == 0 || head[1]>>3&3 != 3 {
			return 0, errors.New("歌曲转码没有完整的 MP3 帧")
		}
		hz := [...]int{44100, 48000, 32000}[head[2]>>2&3]
		if rate != 0 && hz != rate || !source.ServerTags && n != 144000*kbps/hz+int(head[2]>>1&1) {
			return 0, errors.New("歌曲转码的 MP3 规格不符")
		}
		if _, err := r.Discard(n); err != nil {
			return 0, io.ErrUnexpectedEOF
		}
		rate, frames = hz, frames+1
	}
	measured := time.Duration(frames*1152) * time.Second / time.Duration(rate)
	if duration > 0 && source.Format != "dts" {
		gap := duration - measured
		// The library server also checks its reported missing final piece.
		limit := 250 * time.Millisecond
		if source.ServerTags {
			limit = 1250 * time.Millisecond // Subsonic durations are whole seconds.
		}
		if gap.Abs() > limit && !(allowMissingTail && rate == 48000 && gap > 0 && gap <= 2350*time.Millisecond) {
			return 0, errors.New("歌曲转码时长与原件不符")
		}
	}
	return measured, nil
}
