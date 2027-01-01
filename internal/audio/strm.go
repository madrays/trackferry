package audio

import (
	"bufio"
	"errors"
	"io"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
)

// STRMKind 区分 .strm 文件指向远程 HTTP(S) 链接还是本地文件路径。
type STRMKind int

const (
	STRMRemote STRMKind = iota + 1
	STRMLocal
)

// STRM 是解析 .strm 文件后得到的播放目标。扫描期只读取本地几十字节文本，不发起任何网络请求。
type STRM struct {
	Kind   STRMKind
	Target string // 远程为完整 http(s) URL；本地为绝对文件路径
}

const maxSTRMBytes = 16 << 10

var errInvalidSTRM = errors.New("invalid strm file")

// ParseSTRM 读取并解析本地 .strm 文件的首条有效目标行（忽略 UTF-8 BOM、空行与 # 注释）。
func ParseSTRM(p string) (STRM, error) {
	f, err := os.Open(p)
	if err != nil {
		return STRM{}, err
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, maxSTRMBytes+1))
	if err != nil {
		return STRM{}, err
	}
	if len(raw) > maxSTRMBytes {
		return STRM{}, errInvalidSTRM
	}
	text := strings.TrimPrefix(string(raw), "\ufeff")
	sc := bufio.NewScanner(strings.NewReader(text))
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		return parseSTRMTarget(filepath.Dir(p), line)
	}
	return STRM{}, errInvalidSTRM
}

func parseSTRMTarget(baseDir, line string) (STRM, error) {
	lower := strings.ToLower(line)
	if strings.HasPrefix(lower, "http://") || strings.HasPrefix(lower, "https://") {
		u, err := url.Parse(line)
		if err != nil || u.Host == "" {
			return STRM{}, errInvalidSTRM
		}
		return STRM{Kind: STRMRemote, Target: u.String()}, nil
	}
	if strings.HasPrefix(lower, "file://") {
		u, err := url.Parse(line)
		if err != nil || u.Path == "" {
			return STRM{}, errInvalidSTRM
		}
		decoded, err := url.PathUnescape(u.Path)
		if err != nil {
			decoded = u.Path
		}
		return STRM{Kind: STRMLocal, Target: filepath.Clean(decoded)}, nil
	}
	// 拒绝其他未知 URI 协议（如 ftp://、rtsp://、javascript:），避免误把非本地协议当成相对路径。
	if idx := strings.Index(line, "://"); idx > 0 {
		return STRM{}, errInvalidSTRM
	}
	// 兼容 Windows 风格分隔符。
	cleaned := strings.ReplaceAll(line, "\\", "/")
	local := filepath.FromSlash(cleaned)
	if !filepath.IsAbs(local) {
		local = filepath.Join(baseDir, local)
	}
	return STRM{Kind: STRMLocal, Target: filepath.Clean(local)}, nil
}

// knownAudioExts 用于识别像 "晴天.flac.strm" 这类双后缀文件名里的原始音频格式。
var knownAudioExts = map[string]string{
	".mp3":  "mp3",
	".flac": "flac",
	".m4a":  "m4a",
	".aac":  "aac",
	".ogg":  "ogg",
	".wav":  "wav",
	".wma":  "wma",
}

func knownFormat(ext string) string {
	if f := knownAudioExts[ext]; f != "" {
		return f
	}
	return ExtendedFormat(ext)
}

// STRMFormat 从 .strm 文件名（以及可选的目标 URL/路径）推断内层音频格式；
// 无法从后缀看出时返回 "strm"，保证 Emby/本地网盘裸 .strm 都能正常入库与播放。
func STRMFormat(name, target string) string {
	if ext := STRMInnerExt(name, target); ext != "" {
		if f := knownFormat(ext); f != "" {
			return f
		}
	}
	return "strm"
}

// STRMInnerExt trusts a known target suffix. Only an opaque HTTP link (or
// a remote listing without a target) needs the pointer filename as a hint.
func STRMInnerExt(name, target string) string {
	if target != "" {
		u, err := url.Parse(target)
		if err != nil || !strings.EqualFold(u.Scheme, "http") && !strings.EqualFold(u.Scheme, "https") {
			return strings.ToLower(filepath.Ext(target))
		}
		if ext := strings.ToLower(path.Ext(u.Path)); knownFormat(ext) != "" {
			return ext
		}
	}
	inner := strings.TrimSuffix(name, path.Ext(name))
	if ext := strings.ToLower(path.Ext(inner)); strings.EqualFold(path.Ext(name), ".strm") && knownFormat(ext) != "" {
		return ext
	}
	return ""
}

// StripMediaExt 剥离单层扩展名；若为 .strm 则继续剥离内层常见音频扩展名，避免歌名残留 ".flac"。
func StripMediaExt(base string) string {
	ext := strings.ToLower(path.Ext(base))
	if ext == "" {
		return base
	}
	base = strings.TrimSuffix(base, path.Ext(base))
	if ext == ".strm" {
		if inner := strings.ToLower(path.Ext(base)); knownFormat(inner) != "" {
			base = strings.TrimSuffix(base, path.Ext(base))
		}
	}
	return base
}
