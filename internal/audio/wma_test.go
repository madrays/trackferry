package audio

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"testing"
	"time"
)

// 只构造 ASF 结构和虚构的媒体字节。每个变体都按实际包长重写外层大小和包数。
func wmaTestObject(id string, parts ...[]byte) []byte {
	b := append([]byte(id), make([]byte, 8)...)
	for _, part := range parts {
		b = append(b, part...)
	}
	binary.LittleEndian.PutUint64(b[16:], uint64(len(b)))
	return b
}

func wmaTestExtension(objects ...[]byte) []byte {
	h := []byte("\x11\xd2\xd3\xab\xba\xa9\xcf\x11\x8e\xe6\x00\xc0\x0c\x20\x53\x65\x06\x00")
	data := bytes.Join(objects, nil)
	return wmaTestObject(asfExtension, binary.LittleEndian.AppendUint32(h, uint32(len(data))), data)
}

func wmaTestFile(packet []byte, objects ...[]byte) []byte {
	le := binary.LittleEndian
	file := make([]byte, 80)
	copy(file, "synthetic-asf-id")
	le.PutUint64(file[32:], 1)
	le.PutUint64(file[40:], (3100+186)*10_000)
	le.PutUint64(file[48:], 186*10_000)
	le.PutUint64(file[56:], 3100)
	le.PutUint32(file[64:], 2)
	le.PutUint32(file[68:], uint32(len(packet)))
	le.PutUint32(file[72:], uint32(len(packet)))
	le.PutUint32(file[76:], 128000)
	h := le.AppendUint32(nil, uint32(len(objects)+1))
	header := wmaTestObject(asfHeader, append(h, 1, 2), wmaTestObject(asfFile, file), bytes.Join(objects, nil))
	data := le.AppendUint64(bytes.Clone(file[:16]), 1)
	b := append(header, wmaTestObject(asfData, append(data, 1, 1), packet)...)
	le.PutUint64(b[30+24+16:], uint64(len(b)))
	return b
}

func wmaTestStream(id uint16) []byte {
	// 双声道 WMAv2，44.1 kHz、128 kbps，每块 2048 个采样，附带 Audio Spread。
	b := make([]byte, 54)
	copy(b, asfAudio)
	copy(b[16:], "\xbf\xc3\xcd\x50\x61\x8f\xcf\x11\x8b\xb2\x00\xaa\x00\xb4\xe2\x20")
	b[40], b[44] = 28, 8
	binary.LittleEndian.PutUint16(b[48:], id)
	wave := []byte{0x61, 1, 2, 0, 0x44, 0xac, 0, 0, 0x80, 0x3e, 0, 0, 0xe7, 2, 16, 0, 10, 0,
		0, 0, 0, 0, 1, 0, 0, 0, 0, 0}
	return wmaTestObject(asfStream, b, wave, []byte{1, 0xe7, 2, 0xe7, 2, 1, 0, 0})
}

func wmaTestPacket() []byte {
	// 常见的 3200 字节包。纠错头、单字节填充长度、四个带两字节长度的载荷。
	p := []byte{0x82, 0, 0, 0x09, 0x5d, 147, 0, 0, 0, 0, 139, 0, 0x84}
	for i, ms := range []uint32{3100, 3146, 3193, 3239} {
		p = append(p, 1, byte(i+1), 0, 0, 0, 0, 8, 0xe7, 2, 0, 0)
		p = binary.LittleEndian.AppendUint32(p, ms)
		p = append(p, 0xe7, 2)
		p = append(p, make([]byte, 743)...)
	}
	return append(p, make([]byte, 147)...)
}

func checkWMAFile(t *testing.T, data []byte, valid bool) {
	t.Helper()
	m, err := ReadMeta(bytes.NewReader(data), ".wma", int64(len(data)))
	if valid {
		if err != nil || m.SampleRate != 44100 || m.Bits != 16 || m.Kbps != 128 || m.Duration != 186*time.Millisecond {
			t.Fatalf("WMAv2 metadata: %+v, %v", m, err)
		}
	} else if !errors.Is(err, errFormat) {
		t.Fatalf("expected a format error, got %+v, %v", m, err)
	}
}

func TestWMAWithLeadingID3(t *testing.T) {
	asf := wmaTestFile(wmaTestPacket(), wmaTestStream(1))
	// 前置标签不计入 ASF 的文件长度。只在标签标明的边界找 ASF。
	for _, tag := range []string{
		"ID3\x03\x00\x00\x00\x00\x00\x00",
		"ID3\x03\x00\x00\x00\x00\x01\x00" + string(make([]byte, 128)),
		"ID3\x04\x00\x10\x00\x00\x00\x00" + "3DI\x04\x00\x10\x00\x00\x00\x00",
	} {
		checkWMAFile(t, append([]byte(tag), asf...), true)
		checkWMAFile(t, append([]byte(tag), asf[:len(asf)-1]...), false)
	}
	for _, tag := range []string{
		"ID3\x03\x00\x00\x00\x00\x00\x01",
		"ID3\x03\x00\x00\x00\x00\x00\x80",
		"ID3\x03\x00\x00\x7f\x7f\x7f\x7f",
		"not a tag",
	} {
		checkWMAFile(t, append([]byte(tag), asf...), false)
	}
}

func TestWMAFirstPacket(t *testing.T) {
	multi := wmaTestPacket()
	// 纠错头、单载荷，复制数据含媒体对象大小和时间戳。
	single := []byte{0x82, 0, 0, 0, 0x5d, 0, 0, 0, 0, 46, 0, 0x81, 1, 0, 0, 0, 0, 8, 0xe7, 2, 0, 0, 0x1c, 12, 0, 0}
	single = append(single, make([]byte, 743)...)
	// 无纠错头，显式包长、序号、填充长度。
	explicit := append([]byte{0x4a, 0x5d, 0, 0, 1, 3}, single[5:]...)
	explicit = append(explicit, 0, 0, 0)
	binary.LittleEndian.PutUint16(explicit[2:], uint16(len(explicit)))
	// 复制数据长 1，时间增量后跟两个压缩子载荷。
	compressed := []byte{0, 0x5d, 0, 0, 0, 0, 92, 0, 1, 1, 0x1c, 12, 0, 0, 1, 46, 2, 0, 0, 3, 0, 0, 0}
	file := func(packet []byte) []byte {
		return wmaTestFile(packet, wmaTestExtension(), wmaTestStream(1))
	}
	for _, p := range [][]byte{single, multi, explicit, compressed} {
		checkWMAFile(t, file(p), true)
	}
	full := file(single)
	if _, err := ReadMeta(bytes.NewReader(full[:len(full)-1]), ".wma", int64(len(full))); !errors.Is(err, errFormat) {
		t.Fatalf("packet shortened after stat: %v", err)
	}
	change := func(p []byte, i int, value byte) []byte {
		b := bytes.Clone(p)
		b[i] = value
		return b
	}
	for name, p := range map[string][]byte{
		"onlyStreamAndNumber":  single[:13],
		"missingReplicaLength": single[:17],
		"shortReplica":         single[:25],
		"missingMedia":         single[:26],
		"shortObject":          single[:len(single)-1],
		"invalidReplica":       change(single, 17, 7),
		"fragmentOverflow":     change(single, 13, 1),
		"undeclaredStream":     change(single, 11, 2),
		"invalidStreamWidth":   change(single, 4, 0x1d),
		"tooLong":              change(explicit, 3, 4),
		"paddingEatsAudio":     change(explicit, 5, 4),
		"emptySubPayload":      change(compressed, 16, 0),
		"shortSubPayload":      compressed[:len(compressed)-1],
		"noLengthField":        change(multi, 12, 4),
		"wrongCount":           change(multi, 12, 0x83),
		"lastLengthOverflow":   change(multi, 13+3*760+15, 0xe8),
		"paddingAsPayload":     change(multi, 5, 148),
	} {
		t.Run(name, func(t *testing.T) { checkWMAFile(t, file(p), false) })
	}
}

func wmaTestNested(id byte, stream []byte) []byte {
	// Extended Stream Properties 中两组变长数据都非空，之后才是 Stream Properties。
	h := make([]byte, 64)
	h[48], h[60], h[62] = id, 1, 1
	name := []byte{0, 0, 4, 0, 'A', 0, 0, 0}
	system := make([]byte, 22)
	copy(system, "test-asf-payload")
	system[18] = 2
	return wmaTestObject(asfExtStream, h, name, system, []byte{1, 0}, stream)
}

func TestWMAStreamTypes(t *testing.T) {
	audio, packet := wmaTestStream(1), wmaTestPacket()
	command := func(flags uint16) []byte {
		b := make([]byte, 54)
		copy(b, "\xc0\xcf\xda\x59\xe6\x59\xd0\x11\xa3\xac\x00\xa0\xc9\x03\x48\xf6")
		copy(b[16:], "\x00\x57\xfb\x20\x55\x5b\xcf\x11\xa8\xfd\x00\x80\x5f\x5c\x44\x2b")
		binary.LittleEndian.PutUint16(b[48:], flags)
		return wmaTestObject(asfStream, b)
	}
	checkWMAFile(t, wmaTestFile(packet, wmaTestExtension(wmaTestNested(1, audio))), true)
	checkWMAFile(t, wmaTestFile(packet, command(2), audio), true)
	// 首段是 Text 命令，后面才有音频。单有命令载荷不算音频文件。
	text := []byte{'T', 0, 'e', 0, 'x', 0, 't', 0, 0, 0, 'A', 0, 0, 0}
	cmd := []byte{2, 1, 0, 0, 0, 0, 8, 14, 0, 0, 0, 0x1c, 12, 0, 0}
	only := append([]byte{0, 0x5d, 0, 0, 0, 0, 0, 0}, cmd...)
	only = append(only, text...)
	mixed := append(bytes.Clone(packet[:13]), cmd...)
	mixed = append(mixed, 14, 0)
	mixed = append(mixed, text...)
	mixed[12]++
	mixed = append(mixed, packet[13:]...)
	checkWMAFile(t, wmaTestFile(mixed, audio, wmaTestExtension(wmaTestNested(2, command(2)))), true)
	checkWMAFile(t, wmaTestFile(only, command(2), audio), false)
	checkWMAFile(t, wmaTestFile(only, command(2)), false)
	wrong := command(2)
	wrong[24+40] = 1
	wrong = append(wrong, 0)
	binary.LittleEndian.PutUint64(wrong[16:], uint64(len(wrong)))
	unknown := command(2)
	unknown[24] ^= 1
	shortName := wmaTestNested(2, command(2))
	shortName[24+64+3] = 1
	shortSystem := wmaTestNested(2, command(2))
	shortSystem[24+64+8+18] = 255
	for name, extra := range map[string][]byte{
		"unknown":          unknown,
		"typedCommand":     wrong,
		"duplicateStream":  command(1),
		"encryptedCommand": command(0x8002),
		"wrongParent":      wmaTestExtension(wmaTestNested(3, command(2))),
		"encryptedAudio":   wmaTestExtension(wmaTestNested(2, wmaTestStream(0x8002))),
		"shortName":        wmaTestExtension(shortName),
		"shortSystem":      wmaTestExtension(shortSystem),
	} {
		t.Run(name, func(t *testing.T) { checkWMAFile(t, wmaTestFile(packet, audio, extra), false) })
	}
}

// 用虚拟空洞表示封面，测试本身也不分配大块内存。
type wmaTestPicture struct {
	before, after []byte
	gap, read     int64
	afterErr      error
}

func (r *wmaTestPicture) ReadAt(dst []byte, off int64) (int, error) {
	r.read += int64(len(dst))
	start := int64(len(r.before))
	end := start + r.gap
	n := 0
	if off < start {
		n = copy(dst, r.before[off:])
		off += int64(n)
	}
	if off >= start && off < end {
		k := min(int64(len(dst)-n), end-off)
		clear(dst[n : n+int(k)])
		n += int(k)
		off += k
	}
	if n < len(dst) {
		if r.afterErr != nil {
			return n, r.afterErr
		}
		return n + copy(dst[n:], r.after[off-end:]), nil
	}
	return n, nil
}

func (r *wmaTestPicture) meta() (Meta, error) {
	size := int64(len(r.before)+len(r.after)) + r.gap
	return ReadMeta(io.NewSectionReader(r, 0, size), ".wma", size)
}

func wmaTestLargeCover(gap uint64, extra ...[]byte) *wmaTestPicture {
	le := binary.LittleEndian
	text := func(s string) []byte {
		var b []byte
		for _, c := range s + "\x00" {
			b = le.AppendUint16(b, uint16(c))
		}
		return b
	}
	record := func(key string, kind uint16, size uint32) []byte {
		name := text(key)
		h := le.AppendUint16(make([]byte, 4), uint16(len(name)))
		h = le.AppendUint16(h, kind)
		return append(le.AppendUint32(h, size), name...)
	}
	picture := le.AppendUint32([]byte{3}, uint32(gap))
	picture = append(picture, text("image/jpeg")...)
	picture = append(picture, 0, 0)
	first := record("WM/Picture", 1, uint32(len(picture))+uint32(gap))
	album := text("山风")
	metadata := wmaTestObject(asfMetaLibrary, []byte{2, 0}, first, picture,
		record("WM/AlbumTitle", 0, uint32(len(album))), album)
	le.PutUint64(metadata[16:], uint64(len(metadata))+gap)
	ext := wmaTestExtension(append([][]byte{metadata}, extra...)...)
	le.PutUint64(ext[16:], uint64(len(ext))+gap)
	le.PutUint32(ext[24+18:], uint32(len(ext)-46)+uint32(gap))
	stream := wmaTestStream(1)
	data := wmaTestFile(wmaTestPacket(), stream, ext)
	le.PutUint64(data[16:], le.Uint64(data[16:])+gap)
	le.PutUint64(data[30+24+16:], uint64(len(data))+gap)
	at := 30 + 104 + len(stream) + 46 + 24 + 2 + len(first) + len(picture)
	return &wmaTestPicture{before: data[:at], after: data[at:], gap: int64(gap)}
}

func TestWMALargeCover(t *testing.T) {
	const gap = 9 << 20
	r := wmaTestLargeCover(gap)
	m, err := r.meta()
	if err != nil || m.Album != "山风" || m.SampleRate != 44100 || r.read > maxTag {
		t.Fatalf("after picture: %+v, %v, read %d bytes", m, err, r.read)
	}
	ioFailure := errors.New("read failure after picture")
	r.afterErr = ioFailure
	if _, err := r.meta(); !errors.Is(err, ioFailure) {
		t.Fatalf("lost read error: %v", err)
	}
	video := wmaTestStream(2)
	copy(video[24:], "\xc0\xef\x19\xbc\x4d\x5b\xcf\x11\xa8\xfd\x00\x80\x5f\x5c\x44\x2b")
	badTag := wmaTestLargeCover(gap)
	// 第一个属性的值长度越过 Metadata Library 对象。
	const pictureSizeAt = 30 + 104 + 114 + 46 + 24 + 2 + 8
	binary.LittleEndian.PutUint32(badTag.before[pictureSizeAt:], ^uint32(0))
	for name, r := range map[string]*wmaTestPicture{
		"pastParent":      badTag,
		"excessiveHeader": wmaTestLargeCover(128 << 20),
		"nestedVideo":     wmaTestLargeCover(gap, wmaTestNested(2, video)),
		"encryptedStream": wmaTestLargeCover(gap, wmaTestNested(2, wmaTestStream(0x8002))),
		"protection":      wmaTestLargeCover(gap, wmaTestObject(asfAdvEncryption, make([]byte, 16))),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := r.meta(); !errors.Is(err, errFormat) || r.read > maxTag {
				t.Fatalf("damaged header: %v, read %d bytes", err, r.read)
			}
		})
	}
}
