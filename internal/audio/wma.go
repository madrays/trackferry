package audio

import (
	"encoding/binary"
	"fmt"
	"io"
	"math"
	"strconv"
	"strings"
	"time"
)

// ErrEncryptedWMA 只在 ASF 明示内容保护或流加密时返回。
var ErrEncryptedWMA = fmt.Errorf("encrypted WMA: %w", errFormat)

// ASF 对象和媒体类型的 GUID，按文件中的字节顺序。
const (
	asfHeader         = "\x30\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c"
	asfData           = "\x36\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c"
	asfFile           = "\xa1\xdc\xab\x8c\x47\xa9\xcf\x11\x8e\xe4\x00\xc0\x0c\x20\x53\x65"
	asfStream         = "\x91\x07\xdc\xb7\xb7\xa9\xcf\x11\x8e\xe6\x00\xc0\x0c\x20\x53\x65"
	asfAudio          = "\x40\x9e\x69\xf8\x4d\x5b\xcf\x11\xa8\xfd\x00\x80\x5f\x5c\x44\x2b"
	asfCommand        = "\xc0\xcf\xda\x59\xe6\x59\xd0\x11\xa3\xac\x00\xa0\xc9\x03\x48\xf6"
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

// 允许跳过 Metadata Library 中的大封面。整个 Header 的跨度另设上限，
// 实际读取仍受 maxTag 限制，内外两层共用对象和变长记录的计数。
const (
	maxASFHeader  = 64 << 20
	maxASFObjects = 1024
	maxASFRecords = 1024
)

type wmaInfo struct {
	Meta
	file        []byte
	streams     [128]string
	objectCount int
	records     int
	skippedTags uint64
}

type asfInput struct {
	f      io.ReadSeeker
	pos    uint64
	budget int
	err    error
}

// 子区间只能从父区间剩余的字节中划出。跳过的内容在下次读取时才定位。
type asfSection struct {
	in        *asfInput
	off, left uint64
}

func (s *asfSection) take(n uint64) (asfSection, bool) {
	if n > s.left {
		return asfSection{}, false
	}
	part := asfSection{s.in, s.off, n}
	s.off += n
	s.left -= n
	return part, true
}

func (s *asfSection) skip(n uint64) bool {
	_, ok := s.take(n)
	return ok
}

func (s *asfSection) read(dst []byte) bool {
	in := s.in
	if in.err != nil || len(dst) > in.budget || uint64(len(dst)) > s.left {
		return false
	}
	if s.off != in.pos {
		if _, in.err = in.f.Seek(int64(s.off), io.SeekStart); in.err != nil {
			return false
		}
	}
	if _, in.err = io.ReadFull(in.f, dst); in.err != nil {
		return false
	}
	in.budget -= len(dst)
	s.skip(uint64(len(dst)))
	in.pos = s.off
	return true
}

// 只读 Header 中需要的字段、Data 对象头和首包结构。大小来自打开的原文件，
// 不按音频码率反推时长（ASF 还有预卷、填充和索引）。
func readWMA(f io.ReadSeeker, size int64) (Meta, error) {
	if size < 30+50 {
		return Meta{}, errFormat
	}
	le := binary.LittleEndian
	in := &asfInput{f: f, budget: maxTag}
	src := asfSection{in, 0, uint64(size)}
	var h [30]byte
	if !src.read(h[:]) {
		return Meta{}, readOrFormat(in.err)
	}
	// 有些标签工具把 ID3v2 写在 ASF 前面。只跳过这一份标签，
	// ASF 内声明的长度、元数据和首包仍从真正的文件头开始核对。
	if off := ID3Size(h[:]); off > 0 {
		if h[3] == 4 && h[5]&0x10 != 0 {
			off += 10 // ID3v2.4 的可选尾部不计入标签正文
		}
		if h[3] < 2 || h[3] > 4 || binary.BigEndian.Uint32(h[6:10])&0x80808080 != 0 ||
			off > maxASFHeader || size-off < 30+50 {
			return Meta{}, errFormat
		}
		size -= off
		src = asfSection{in, uint64(off), uint64(size)}
		if !src.read(h[:]) {
			return Meta{}, readOrFormat(in.err)
		}
	}
	n := le.Uint64(h[16:])
	count := le.Uint32(h[24:])
	if string(h[:16]) != asfHeader || h[29] != 2 || n < 30 || n > maxASFHeader || n > uint64(size)-50 || count > maxASFObjects {
		return Meta{}, errFormat
	}
	header, _ := src.take(n - 30)
	var w wmaInfo
	var data [50]byte
	if w.objects(header, false) != int(count) || w.file == nil || w.SampleRate == 0 ||
		n-w.skippedTags > maxTag || !src.read(data[:]) {
		return Meta{}, readOrFormat(in.err)
	}
	file := w.file
	length, packets := le.Uint64(data[16:]), le.Uint64(data[40:])
	// 编辑歌词或封面后，File Properties 的 File Size 可能仍是旧值。
	// 用实际文件大小核对 Data 对象，再按包数和包长检查音频是否完整。
	if string(data[:16]) != asfData || string(data[24:40]) != string(file[:16]) ||
		length <= 50 || length > uint64(size)-n ||
		packets == 0 || packets != le.Uint64(file[32:]) {
		return Meta{}, errFormat
	}
	payload := length - 50
	minSize, maxSize := uint64(le.Uint32(file[68:])), uint64(le.Uint32(file[72:]))
	if !asfPacketSizes(payload, packets, minSize, maxSize) {
		return Meta{}, errFormat
	}
	// Play Duration 按 100 ns 计，Preroll 按毫秒计。ASF 包时间戳是 32 位毫秒数。
	play, preroll := le.Uint64(file[40:]), le.Uint64(file[56:])
	if play/10_000 <= preroll || play/10_000-preroll > math.MaxUint32 {
		return Meta{}, errFormat
	}
	w.Duration = time.Duration(play-preroll*10_000) * 100
	// 上面已核对最小包长，给后续包留足空间，首包不能向下一包借字节。
	first, _ := src.take(min(maxSize, payload-(packets-1)*minSize))
	if !w.firstPacket(first, payload, packets, minSize, maxSize) {
		return Meta{}, readOrFormat(in.err)
	}
	return w.Meta, nil
}

// 每个对象都必须落在父对象内。要检查完所有流和扩展头，不能遇到第一条音频就返回。
func (w *wmaInfo) objects(s asfSection, extension bool) int {
	le := binary.LittleEndian
	count := 0
	var h [24]byte
	for s.left != 0 {
		if w.objectCount >= maxASFObjects || !s.read(h[:]) {
			return -1
		}
		w.objectCount++
		n := le.Uint64(h[16:])
		if n < 24 {
			return -1
		}
		body, ok := s.take(n - 24)
		if !ok {
			return -1
		}
		id := string(h[:16])
		switch id {
		case asfEncryption, asfExtEncryption, asfAdvEncryption:
			s.in.err = ErrEncryptedWMA
			return -1
		case asfFile:
			if extension || w.file != nil {
				return -1
			}
			w.file = make([]byte, 80)
			if !body.read(w.file) {
				return -1
			}
		case asfStream:
			if !w.stream(body, 0) {
				return -1
			}
		case asfExtension:
			var ext [22]byte
			if extension || !body.read(ext[:]) || uint64(le.Uint32(ext[18:])) != body.left || w.objects(body, true) < 0 {
				return -1
			}
		case asfExtStream:
			if !w.extendedStream(body) {
				return -1
			}
		case asfDescription:
			if !w.description(body) {
				return -1
			}
		case asfExtDescription, asfMetadata, asfMetaLibrary:
			if !w.tags(body, id != asfExtDescription) {
				return -1
			}
		}
		count++
	}
	return count
}

// Extended Stream Properties 的两组变长记录后还可内嵌 Stream Properties。
func (w *wmaInfo) extendedStream(s asfSection) bool {
	var b [64]byte
	if !s.read(b[:]) {
		return false
	}
	le := binary.LittleEndian
	id := le.Uint16(b[48:])
	names, systems := le.Uint16(b[60:]), le.Uint16(b[62:])
	w.records += int(names) + int(systems)
	if w.records > maxASFRecords {
		return false
	}
	for range names {
		if !s.read(b[:4]) || !s.skip(uint64(le.Uint16(b[2:]))) {
			return false
		}
	}
	for range systems {
		if !s.read(b[:22]) || !s.skip(uint64(le.Uint32(b[18:]))) {
			return false
		}
	}
	if s.left == 0 {
		return true
	}
	w.objectCount++
	return id != 0 && w.objectCount <= maxASFObjects && s.read(b[:24]) && string(b[:16]) == asfStream &&
		le.Uint64(b[16:]) == s.left+24 && w.stream(s, id)
}

func (w *wmaInfo) stream(s asfSection, parentID uint16) bool {
	var b [54]byte
	if !s.read(b[:]) {
		return false
	}
	le := binary.LittleEndian
	n, ec := le.Uint32(b[40:]), le.Uint32(b[44:])
	flags := le.Uint16(b[48:])
	id := flags & 0x7f
	if id == 0 || parentID != 0 && id != parentID || w.streams[id] != "" || uint64(n)+uint64(ec) > s.left {
		return false
	}
	if flags&0x8000 != 0 {
		s.in.err = ErrEncryptedWMA
		return false
	}
	// ASF 9.3 的命令流没有类型数据。只登记流号，不解释命令，也不把它算作音频。
	if string(b[:16]) == asfCommand && n == 0 && s.left == uint64(ec) {
		w.streams[id] = asfCommand
		return true
	}
	var wave [40]byte // WAVEFORMATEX 和可选的 WAVEFORMATEXTENSIBLE 前缀
	if string(b[:16]) != asfAudio || n < 18 || !s.read(wave[:min(n, 40)]) {
		return false
	}
	codec, channels := le.Uint16(wave[:]), le.Uint16(wave[2:])
	rate, avg := le.Uint32(wave[4:]), le.Uint32(wave[8:])
	align, bits, extra := le.Uint16(wave[12:]), le.Uint16(wave[14:]), le.Uint16(wave[16:])
	if channels == 0 || channels > 8 || rate < 1000 || rate > 384000 || align == 0 || bits > 64 || uint32(extra) > n-18 {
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
	w.streams[id] = asfAudio
	if w.SampleRate == 0 {
		w.SampleRate, w.Bits, w.Kbps = int(rate), int(bits), int((uint64(avg)*8+500)/1000)
	}
	return true
}

// 用除法核对包长范围，避免损坏的包数乘包长溢出。
func asfPacketSizes(size, count, low, high uint64) bool {
	if count == 0 {
		return size == 0
	}
	return low != 0 && size/count >= low && (size-1)/count < high
}

// 包头和载荷头的变长整数由两位标志指定宽度。
func (s *asfSection) field(flags byte) (uint64, bool) {
	width := [4]int{0, 1, 2, 4}[flags&3]
	var b [4]byte
	if width != 0 && !s.read(b[:width]) {
		return 0, false
	}
	return uint64(binary.LittleEndian.Uint32(b[:])), true
}

// ASF 5.2。只探测首包，逐个检查载荷，不能把纠错、复制数据或尾部填充当作音频。
func (w *wmaInfo) firstPacket(p asfSection, total, packets, minSize, maxSize uint64) bool {
	start, limit := p.off, p.left
	var b [1]byte
	if !p.read(b[:]) {
		return false
	}
	if b[0]&0x80 != 0 {
		if b[0]&0x70 != 0 || !p.skip(uint64(b[0]&15)) || !p.read(b[:]) {
			return false
		}
	}
	flags := b[0]
	if !p.read(b[:]) || b[0]>>6 != 1 { // 流号固定占一个字节
		return false
	}
	props := b[0]
	length, ok := p.field(flags >> 5)
	if flags&0x60 == 0 {
		length = limit
	}
	if !ok || length == 0 || length > limit || !asfPacketSizes(total-max(length, minSize), packets-1, minSize, maxSize) {
		return false
	}
	if _, ok := p.field(flags >> 1); !ok { // 序号
		return false
	}
	padding, ok := p.field(flags >> 3)
	if !ok || !p.skip(6) || padding >= length || p.off-start >= length-padding {
		return false
	}
	p.left = length - padding - (p.off - start)
	count, sizeType := byte(1), byte(0)
	if flags&1 != 0 {
		if !p.read(b[:]) {
			return false
		}
		count, sizeType = b[0]&0x3f, b[0]>>6
		if count == 0 || sizeType == 0 {
			return false
		}
	}
	audio, subCount := false, 0
	for range count {
		if !p.read(b[:]) {
			return false
		}
		stream := w.streams[b[0]&0x7f]
		if stream == "" {
			return false
		}
		if _, ok := p.field(props >> 4); !ok { // 媒体对象号
			return false
		}
		offset, ok := p.field(props >> 2)
		if !ok {
			return false
		}
		rep, ok := p.field(props)
		if !ok || rep > 1 && rep < 8 {
			return false
		}
		replica, ok := p.take(rep)
		if !ok {
			return false
		}
		var object uint64
		if rep >= 8 {
			if object, ok = replica.field(3); !ok {
				return false
			}
		}
		size := p.left
		if sizeType != 0 {
			if size, ok = p.field(sizeType); !ok {
				return false
			}
		}
		body, ok := p.take(size)
		if !ok || size == 0 {
			return false
		}
		switch {
		case rep >= 8:
			// 媒体对象可以跨包，当前片段必须在对象内，余下部分也要有空间。
			if offset+size > object || object-offset > total-(body.off-start)-padding {
				return false
			}
		case rep == 1:
			// 压缩载荷用 offset 存起始时间，随后的每个子载荷自带一字节长度。
			if props&0x0c == 0 {
				return false
			}
			for body.left != 0 {
				subCount++
				if subCount > maxASFRecords || !body.read(b[:]) || b[0] == 0 || !body.skip(uint64(b[0])) {
					return false
				}
			}
		}
		audio = audio || stream == asfAudio
	}
	// 文件可能在取到大小后被截短。最后一次跳过也要确认首包实际存在。
	last := asfSection{p.in, start + max(length, minSize) - 1, 1}
	return audio && p.left == 0 && last.read(b[:])
}

func asfText(b []byte) string {
	return strings.Trim(decodeID3Text(1, b), "\x00\ufeff ")
}

func (w *wmaInfo) description(s asfSection) bool {
	var lengths [10]byte
	if !s.read(lengths[:]) {
		return false
	}
	var text [4096]byte
	for i, field := range []*string{&w.Title, &w.Artist} {
		n := uint64(binary.LittleEndian.Uint16(lengths[2*i:]))
		value, ok := s.take(n)
		if !ok {
			return false
		}
		buf := text[:min(n, uint64(len(text)))]
		if !value.read(buf) {
			return false
		}
		if v := asfText(buf); v != "" {
			*field = v
		}
	}
	return true
}

// Extended Content Description 和 Metadata 的描述符头布局不同。只取文本和
// 曲目、碟号常用的整数，不解码图片或其他二进制属性。
func (w *wmaInfo) tags(s asfSection, metadata bool) bool {
	var b [12]byte
	if !s.read(b[:2]) {
		return false
	}
	le := binary.LittleEndian
	count := int(le.Uint16(b[:]))
	w.records += count
	if w.records > maxASFRecords {
		return false
	}
	var key [128]byte
	var buf [4096]byte
	for range count {
		var nameLen, kind uint16
		var size uint64
		if metadata {
			if !s.read(b[:]) {
				return false
			}
			nameLen, kind, size = le.Uint16(b[4:]), le.Uint16(b[6:]), uint64(le.Uint32(b[8:]))
		} else {
			if !s.read(b[:2]) {
				return false
			}
			nameLen = le.Uint16(b[:])
		}
		name, ok := s.take(uint64(nameLen))
		if !ok || int(nameLen) <= len(key) && !name.read(key[:nameLen]) {
			return false
		}
		if !metadata {
			if !s.read(b[:4]) {
				return false
			}
			kind, size = le.Uint16(b[:]), uint64(le.Uint16(b[2:]))
		}
		data, ok := s.take(size)
		if !ok {
			return false
		}
		if int(nameLen) > len(key) || size > uint64(len(buf)) || kind != 0 && kind != 3 && kind != 5 {
			w.skippedTags += size
			continue
		}
		value := buf[:size]
		if !data.read(value) {
			return false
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
		field := strings.ToLower(asfText(key[:nameLen]))
		switch field {
		default:
			w.Tag(strings.TrimPrefix(field, "wm/"), text)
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
	return true
}
