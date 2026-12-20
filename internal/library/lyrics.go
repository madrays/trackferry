package library

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"golang.org/x/text/encoding/simplifiedchinese"

	"golang.org/x/text/encoding/unicode"
	"trackferry/internal/audio"
)

const maxLyricBytes = 512 << 10

// Lyrics of a song of the music folder: the .lrc next to it, else what its tags carry.
func (l *Library) Lyrics(trackPath string) (string, error) {
	text, err := l.SidecarLyrics(trackPath)
	if err != nil || strings.TrimSpace(text) != "" {
		return text, err
	}
	rel := filepath.FromSlash(trackPath)
	if !filepath.IsLocal(rel) {
		return "", nil
	}
	ext := strings.ToLower(filepath.Ext(rel))
	if formats[ext] == "" {
		return "", nil
	}
	text, err = audio.Lyrics(filepath.Join(l.Dir(), rel), ext)
	if err != nil || len(text) > maxLyricBytes {
		return "", nil // a song that cannot be read simply has no lyrics
	}
	return strings.TrimPrefix(text, "\ufeff"), nil
}

func (l *Library) SidecarLyrics(trackPath string) (string, error) {
	rel := filepath.FromSlash(trackPath)
	if !filepath.IsLocal(rel) || filepath.Ext(rel) == "" {
		return "", nil
	}
	// 将 OpenRoot 锚定到歌曲所在的真实目录：既支持通过软链挂载的 CD2/网盘子目录，
	// 又能严格阻止单曲同目录内的恶意 .lrc 符号链接逃逸读取外部文件。
	songDir := filepath.Dir(filepath.Join(l.Dir(), rel))
	root, err := os.OpenRoot(songDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return "", nil
		}
		return "", err
	}
	defer root.Close()
	name := filepath.Base(rel)
	base := strings.TrimSuffix(name, filepath.Ext(name))
	bases := []string{base}
	if strings.EqualFold(filepath.Ext(name), ".strm") {
		if stripped := audio.StripMediaExt(name); stripped != base && stripped != "" {
			bases = append(bases, stripped)
		}
	}
	for _, b := range bases {
		for _, ext := range []string{".lrc", ".LRC"} {
			info, err := root.Stat(b + ext)
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			if err != nil {
				return "", err
			}
			if !info.Mode().IsRegular() || info.Size() > maxLyricBytes {
				return "", nil
			}
			file, err := root.Open(b + ext)
			if err != nil {
				return "", err
			}
			raw, err := io.ReadAll(io.LimitReader(file, maxLyricBytes+1))
			file.Close()
			if err != nil {
				return "", err
			}
			if len(raw) > maxLyricBytes {
				return "", nil
			}
			switch {
			case bytes.HasPrefix(raw, []byte{0xff, 0xfe}), bytes.HasPrefix(raw, []byte{0xfe, 0xff}):
				raw, err = unicode.UTF16(unicode.LittleEndian, unicode.UseBOM).NewDecoder().Bytes(raw)
			case !utf8.Valid(raw):
				raw, err = simplifiedchinese.GB18030.NewDecoder().Bytes(raw)
			}
			return strings.TrimPrefix(string(raw), "\ufeff"), err
		}
	}
	return "", nil
}
