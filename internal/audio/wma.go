package audio

import (
	"encoding/binary"
	"io"
	"math"
	"strconv"
	"strings"
	"time"
)

// ASF 对象和媒体类型的 GUID，按文件中的字节顺序。
const (
	asfHeader         = "\x30\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c"
	asfData           = "\x36\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c"
	asfFile           = "\xa1\xdc\xab\x8c\x47\xa9\xcf\x11\x8e\xe4\x00\xc0\x0c\x20\x53\x65"
	asfStream         = "\x91\x07\xdc\xb7\xb7\xa9\xcf\x11\x8e\xe6\x00\xc0\x0c\x20\x53\x65"
	asfAudio          = "\x40\x9e\x69\xf8\x4d\x5b\xcf\x11\xa8\xfd\x00\x80\x5f\x5c\x44\x2b"
	asfExtension      = "\xb5\x03\xbf\x5f\x2e\xa9\xcf\x11\x8e\xe3\x00\xc0\x0c\x20\x53\x65"
	asfExtStream      = "\xcb\xa5\xe6\x14\x72\xc6\x32\x43\x83\x99\xa9\x69\x52\x06\x5b\x5a"
	asfEncryption     = "\xfb\xb3\x11\x22\x23\xbd\xd2\x11\xb4\xb7\x00\xa0\xc9\x55\xfc\x6e"
	asfExtEncryption  = "\x14\xe6\x8a\x29\x22\x26\x17\x4c\xb9\x35\xda\xe0\x7e\xe9\x28\x9c"
	asfAdvEncryption  = "\x33\x85\x05\x43\x81\x69\xe6\x49\x9b\x74\xad\x12\xcb\x86\xd5\x8c"
	asfDescription    = "\x33\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c"
	asfExtDescription = "\x40\xa4\xd0\xd2\x07\xe3\xd2\x11\x97\xf0\x00\xa0\xc9\x5e\xa8\x50"
	asfMetadata       = "\xea\xcb\xf8\xc5\xaf\x5b\x77\x48\x84\x67\xaa\x8c\x44\xfa\x4c\xca"
	asfMetaLibrary    = "\x94\x1c\x23\x44\x98\x94\xd1\x49\xa1\x41\x1d\x13\x4e\x45\x70\x54"
)

type wmaInfo struct {
	Meta
	file    []byte
	streams [128]bool
}

// 只读有上限的 Header、Data 对象头和首包头。大小来自打开的原文件，
// 不按音频码率反推时长（ASF 还有预卷、填充和索引）。
func readWMA(f io.ReadSeeker, size int64) (Meta, error) {
	le := binary.LittleEndian
	var h [30]byte
	if _, err := io.ReadFull(f, h[:]); err != nil {
		return Meta{}, readOrFormat(err)
	}
	n := le.Uint64(h[16:])
	if string(h[:16]) != asfHeader || h[29] != 2 || n < 30 || n > maxTag || int64(n)+50 > size {
		return Meta{}, errFormat
	}
	buf := make([]byte, n-30+50)
	if _, err := io.ReadFull(f, buf); err != nil {
		return Meta{}, readOrFormat(err)
	}
	var w wmaInfo
	count := le.Uint32(h[24:])
	if count > 1024 || w.objects(buf[:n-30], false) != int(count) || w.file == nil || w.SampleRate == 0 {
		return Meta{}, errFormat
	}
	file, data := w.file, buf[n-30:]
	length, packets := le.Uint64(data[16:]), le.Uint64(data[40:])
	declared := le.Uint64(file[16:])
	if string(data[:16]) != asfData || string(data[24:40]) != string(file[:16]) ||
		length <= 50 || length > uint64(size)-n || declared > uint64(size) || declared < n+length ||
		packets == 0 || packets != le.Uint64(file[32:]) {
		return Meta{}, errFormat
	}
	// 用除法核对包长范围，避免损坏的包数乘包长溢出。
	payload := length - 50
	minSize, maxSize := uint64(le.Uint32(file[68:])), uint64(le.Uint32(file[72:]))
	if minSize == 0 || payload/packets < minSize || (payload-1)/packets >= maxSize {
		return Meta{}, errFormat
	}
	// Play Duration 按 100 ns 计，Preroll 按毫秒计。ASF 包时间戳是 32 位毫秒数。
	play, preroll := le.Uint64(file[40:]), le.Uint64(file[56:])
	if play/10_000 <= preroll || play/10_000-preroll > math.MaxUint32 {
		return Meta{}, errFormat
	}
	w.Duration = time.Duration(play-preroll*10_000) * 100
	var prefix [64]byte
	p := prefix[:min(uint64(len(prefix)), payload, maxSize)]
	if _, err := io.ReadFull(f, p); err != nil {
		return Meta{}, readOrFormat(err)
	}
	if !w.firstPayload(p) {
		return Meta{}, errFormat
	}
	return w.Meta, nil
}

// 每个对象都必须落在父对象内。要检查完所有流和扩展头，不能遇到第一条音频就返回。
func (w *wmaInfo) objects(b []byte, extension bool) int {
	le := binary.LittleEndian
	count := 0
	for len(b) != 0 {
		if len(b) < 24 || count >= 1024 {
			return -1
		}
		n := le.Uint64(b[16:])
		if n < 24 || n > uint64(len(b)) {
			return -1
		}
		id, body := string(b[:16]), b[24:n]
		switch id {
		case asfEncryption, asfExtEncryption, asfAdvEncryption:
			return -1
		case asfFile:
			if extension || w.file != nil || len(body) < 80 {
				return -1
			}
			w.file = body
		case asfStream:
			if !w.stream(body) {
				return -1
			}
		case asfExtension:
			if extension || len(body) < 22 || le.Uint32(body[18:]) != uint32(len(body)-22) || w.objects(body[22:], true) < 0 {
				return -1
			}
		case asfExtStream:
			if !w.extendedStream(body) {
				return -1
			}
		case asfDescription:
			if len(body) >= 10 {
				title, author := int(le.Uint16(body)), int(le.Uint16(body[2:]))
				if 10+title+author <= len(body) {
					if v := asfText(body[10 : 10+title]); v != "" {
						w.Title = v
					}
					if v := asfText(body[10+title : 10+title+author]); v != "" {
						w.Artist = v
					}
				}
			}
		case asfExtDescription, asfMetadata, asfMetaLibrary:
			w.tags(body, id != asfExtDescription)
		}
		b = b[n:]
		count++
	}
	return count
}

// Extended Stream Properties 的两组变长记录后还可内嵌 Stream Properties。
func (w *wmaInfo) extendedStream(b []byte) bool {
	if len(b) < 64 {
		return false
	}
	le := binary.LittleEndian
	names, systems := le.Uint16(b[60:]), le.Uint16(b[62:])
	b = b[64:]
	for range names {
		if len(b) < 4 || int(le.Uint16(b[2:])) > len(b)-4 {
			return false
		}
		b = b[4+int(le.Uint16(b[2:])):]
	}
	for range systems {
		if len(b) < 22 || le.Uint32(b[18:]) > uint32(len(b)-22) {
			return false
		}
		b = b[22+le.Uint32(b[18:]):]
	}
	return len(b) == 0 || len(b) >= 24 && string(b[:16]) == asfStream && le.Uint64(b[16:]) == uint64(len(b)) && w.stream(b[24:])
}

func (w *wmaInfo) stream(b []byte) bool {
	if len(b) < 54 || string(b[:16]) != asfAudio {
		return false
	}
	le := binary.LittleEndian
	n, ec := le.Uint32(b[40:]), le.Uint32(b[44:])
	flags := le.Uint16(b[48:])
	id := flags & 0x7f
	if id == 0 || w.streams[id] || flags&0x8000 != 0 || n < 18 || uint64(n)+uint64(ec) > uint64(len(b)-54) {
		return false
	}
	wave := b[54 : 54+n] // WAVEFORMATEX
	codec, channels := le.Uint16(wave), le.Uint16(wave[2:])
	rate, avg := le.Uint32(wave[4:]), le.Uint32(wave[8:])
	align, bits, extra := le.Uint16(wave[12:]), le.Uint16(wave[14:]), le.Uint16(wave[16:])
	if channels == 0 || channels > 8 || rate < 1000 || rate > 384000 || align == 0 || bits > 64 || int(extra) > len(wave)-18 {
		return false
	}
	if codec == 0xfffe { // WAVEFORMATEXTENSIBLE 的 SubFormat
		if extra < 22 || string(wave[26:40]) != "\x00\x00\x00\x00\x10\x00\x80\x00\x00\xaa\x00\x38\x9b\x71" {
			return false
		}
		codec = le.Uint16(wave[24:])
		if valid := le.Uint16(wave[18:]); valid > 0 && valid <= bits {
			bits = valid
		}
	}
	switch codec {
	case 0x0160, 0x0161, 0x0162, 0x0163, 0x000a: // WMA 1、2、Pro、Lossless、Voice
	default:
		return false
	}
	w.streams[id] = true
	if w.SampleRate == 0 {
		w.SampleRate, w.Bits, w.Kbps = int(rate), int(bits), int((uint64(avg)*8+500)/1000)
	}
	return true
}

// 首包应有指向已声明音频流的载荷，排除只有文件头或空白包的文件。
func (w *wmaInfo) firstPayload(p []byte) bool {
	if len(p) > 0 && p[0]&0x80 != 0 {
		n := 1 + int(p[0]&15) // 可选的纠错数据
		if n > len(p) {
			return false
		}
		p = p[n:]
	}
	if len(p) < 2 {
		return false
	}
	width := [4]int{0, 1, 2, 4}
	flags := p[0]
	// 两个标志、包长、序号、填充长度、发送时间和时长。
	i := 2 + width[flags>>5&3] + width[flags>>1&3] + width[flags>>3&3] + 6
	if flags&1 != 0 {
		if i >= len(p) || p[i]&0x3f == 0 {
			return false
		}
		i++
	}
	return i+1 < len(p) && w.streams[p[i]&0x7f]
}

func asfText(b []byte) string {
	return strings.Trim(decodeID3Text(1, b), "\x00\ufeff ")
}

// Extended Content Description 和 Metadata 的描述符头布局不同。只取文本和
// 曲目、碟号常用的整数，不解码图片或其他二进制属性。
func (w *wmaInfo) tags(b []byte, metadata bool) {
	if len(b) < 2 {
		return
	}
	le := binary.LittleEndian
	count := le.Uint16(b)
	b = b[2:]
	for range min(count, 1024) {
		var name []byte
		var kind uint16
		var size uint32
		if metadata {
			if len(b) < 12 || int(le.Uint16(b[4:])) > len(b)-12 {
				return
			}
			end := 12 + int(le.Uint16(b[4:]))
			kind, size = le.Uint16(b[6:]), le.Uint32(b[8:])
			name, b = b[12:end], b[end:]
		} else {
			if len(b) < 6 || int(le.Uint16(b)) > len(b)-6 {
				return
			}
			end := 2 + int(le.Uint16(b))
			kind, size = le.Uint16(b[end:]), uint32(le.Uint16(b[end+2:]))
			name, b = b[2:end], b[end+4:]
		}
		if size > uint32(len(b)) {
			return
		}
		value := b[:size]
		b = b[size:]
		if len(name) > 128 || size > 4096 {
			continue
		}
		var text string
		switch {
		case kind == 0:
			text = asfText(value)
		case kind == 3 && size == 4:
			text = strconv.FormatUint(uint64(le.Uint32(value)), 10)
		case kind == 5 && size == 2:
			text = strconv.Itoa(int(le.Uint16(value)))
		default:
			continue
		}
		if text == "" {
			continue
		}
		switch strings.ToLower(asfText(name)) {
		case "title", "wm/title":
			w.Title = text
		case "author", "wm/artist":
			w.Artist = text
		case "wm/albumtitle":
			w.Album = text
		case "wm/albumartist":
			w.AlbumArtist = text
		case "wm/tracknumber":
			w.TrackNo = parseSlashInt(text)
		case "wm/track":
			if n, err := strconv.ParseUint(text, 10, 16); err == nil && w.TrackNo == 0 {
				w.TrackNo = int(n) + 1
			}
		case "wm/partofset", "wm/discnumber":
			w.DiscNo = parseSlashInt(text)
		}
	}
}
