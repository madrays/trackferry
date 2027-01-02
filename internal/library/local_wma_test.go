package library

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
	"unicode/utf16"

	"trackferry/internal/audio"
)

// 合成 ASF 文件。GUID、长度和数据包均由样例给出，不依赖读取器的常量。
func wmaObject(guid string, body ...[]byte) []byte {
	id, err := hex.DecodeString(guid)
	if err != nil || len(id) != 16 {
		panic("invalid ASF test object")
	}
	b := make([]byte, 24)
	copy(b, id)
	for _, part := range body {
		b = append(b, part...)
	}
	binary.LittleEndian.PutUint64(b[16:], uint64(len(b)))
	return b
}

func wmaExtension(objects ...[]byte) []byte {
	b, _ := hex.DecodeString("11d2d3abbaa9cf118ee600c00c2053650600")
	data := bytes.Join(objects, nil)
	b = binary.LittleEndian.AppendUint32(b, uint32(len(data)))
	return wmaObject("b503bf5f2ea9cf118ee300c00c205365", b, data)
}

func wmaStream(codec, flags uint16) []byte {
	le := binary.LittleEndian
	b, _ := hex.DecodeString("409e69f84d5bcf11a8fd00805f5c442b0057fb20555bcf11a8fd00805f5c442b")
	b = append(b, make([]byte, 22)...)
	le.PutUint32(b[40:], 28)
	le.PutUint16(b[48:], flags)
	// WAVEFORMATEX，单声道、8 kHz、每个 64 字节的块含 512 个采样。
	wave := make([]byte, 28)
	le.PutUint16(wave, codec)
	le.PutUint16(wave[2:], 1)
	le.PutUint32(wave[4:], 8000)
	le.PutUint32(wave[8:], 1000)
	le.PutUint16(wave[12:], 64)
	le.PutUint16(wave[14:], 16)
	le.PutUint16(wave[16:], 10)
	wave[22] = 1
	return wmaObject("9107dcb7b7a9cf118ee600c00c205365", b, wave)
}

func wmaFile(objects ...[]byte) []byte {
	const packets, packetSize, preroll = 20, 26 + 64, 3100
	le := binary.LittleEndian
	file := make([]byte, 80)
	copy(file, "test-wma-file-id")
	le.PutUint64(file[32:], packets)
	le.PutUint64(file[40:], (preroll+64*packets)*10_000)
	le.PutUint64(file[48:], 64*packets*10_000)
	le.PutUint64(file[56:], preroll)
	le.PutUint32(file[64:], 2)
	le.PutUint32(file[68:], packetSize)
	le.PutUint32(file[72:], packetSize)
	le.PutUint32(file[76:], 11250)
	data := make([]byte, 26+packets*packetSize)
	copy(data, file[:16])
	le.PutUint64(data[16:], packets)
	data[24], data[25] = 1, 1
	for i := range packets {
		p := data[26+i*packetSize:]
		copy(p, []byte{0x82, 0, 0, 0, 0x5d})
		le.PutUint32(p[5:], uint32(i*64))
		le.PutUint16(p[9:], 64)
		p[11], p[12], p[17] = 0x81, byte(i+1), 8
		le.PutUint32(p[18:], 64)
		le.PutUint32(p[22:], preroll+uint32(i*64))
	}
	h := le.AppendUint32(nil, uint32(len(objects)+1))
	h = append(h, 1, 2)
	tail := bytes.Join(objects, nil)
	le.PutUint64(file[16:], uint64(30+104+len(tail)+24+len(data)))
	header := wmaObject("3026b2758e66cf11a6d900aa0062ce6c", h, wmaObject("a1dcab8c47a9cf118ee400c00c205365", file), tail)
	return append(header, wmaObject("3626b2758e66cf11a6d900aa0062ce6c", data)...)
}

func taggedWMA() []byte {
	return taggedWMAWithPicture(nil)
}

func taggedWMAWithPicture(picture []byte) []byte {
	le := binary.LittleEndian
	text := func(s string) []byte {
		var b []byte
		for _, v := range utf16.Encode([]rune(s + "\x00")) {
			b = le.AppendUint16(b, v)
		}
		return b
	}
	title, author := text("清泉"), text("溪谷")
	desc := make([]byte, 10)
	le.PutUint16(desc, uint16(len(title)))
	le.PutUint16(desc[2:], uint16(len(author)))
	tags := make([]byte, 2)
	add := func(key string, kind uint16, value []byte) {
		le.PutUint16(tags, le.Uint16(tags)+1)
		name := text(key)
		tags = le.AppendUint16(tags, uint16(len(name)))
		tags = append(tags, name...)
		tags = le.AppendUint16(tags, kind)
		tags = le.AppendUint16(tags, uint16(len(value)))
		tags = append(tags, value...)
	}
	if picture != nil {
		add("WM/Picture", 1, picture)
	}
	add("WM/AlbumTitle", 0, text("山间"))
	add("WM/PartOfSet", 0, text("2/3"))
	add("WM/TrackNumber", 3, le.AppendUint32(nil, 7))
	name, value := text("WM/AlbumArtist"), text("林中")
	meta := make([]byte, 14)
	le.PutUint16(meta, 1)
	le.PutUint16(meta[6:], uint16(len(name)))
	le.PutUint32(meta[10:], uint32(len(value)))
	return wmaFile(wmaExtension(wmaObject("941c23449894d149a1411d134e457054", meta, name, value)),
		wmaObject("3326b2758e66cf11a6d900aa0062ce6c", desc, title, author),
		wmaObject("40a4d0d207e3d21197f000a0c95ea850", tags), wmaStream(0x161, 1))
}

func TestLocalWMAAfterTagEdit(t *testing.T) {
	// 有些标签工具增删封面后，File Properties 仍记着编辑前的文件大小。
	// 这份封面用文件名开头，误作图片类型和 MIME 时会读到 87 和乱码。
	added := taggedWMAWithPicture([]byte("WM/Picture.jpg\x00\x00\x00\x00\x00\xff\xd8\xff\xd9"))
	removed := taggedWMA()
	const fileSizeAt = 30 + 24 + 16
	binary.LittleEndian.PutUint64(added[fileSizeAt:], uint64(len(removed)))
	binary.LittleEndian.PutUint64(removed[fileSizeAt:], uint64(len(added)))
	l, _ := newLib(t, map[string][]byte{
		"added.wma":   added,
		"removed.wma": removed,
		"cut.wma":     added[:len(removed)], // 实际截断到旧大小，音频包已不完整。
	})
	scan(t, l, 2)
	for name, size := range map[string]int{"added.wma": len(added), "removed.wma": len(removed)} {
		row, ok := l.ByPath(name)
		if !ok || row.Size != int64(size) || row.Format != "wma" || row.DurationMS != 1280 ||
			row.Title != "清泉" || row.Album != "山间" || row.TrackNo != 7 || row.Cover != "" {
			t.Errorf("%s: %+v", name, row)
		}
	}
	if root := l.Status().Last.Roots[0]; root.Damaged != 1 || root.Unreadable != 0 || root.EncryptedWMA != 0 ||
		len(root.Samples) != 1 || root.Samples[0] != "cut.wma" {
		t.Fatalf("scan report: %+v", root)
	}
}

func TestLocalWMAFolders(t *testing.T) {
	// 以前只收录远程 WMA。本地后缀现在只决定是否探测，入库还需内容合格。
	if !isScannableExt(".wma") || localFormat(".wma") != "wma" || isScannableExt(".wam") || isScannableExt(".asf") {
		t.Fatal("unexpected local WMA candidates")
	}
	original := taggedWMA()
	l, _ := newLib(t, map[string][]byte{"01.WMA": original, "02.wam": original, "03.asf": original})
	scan(t, l, 1)
	got, ok := l.ByPath("01.WMA")
	if !ok || got.Root != "" || got.Format != "wma" || got.Remote() || got.Cue != nil || FormatCategory(got) != FormatAACOGG ||
		got.Size != int64(len(original)) || got.DurationMS != 1280 || got.SampleRate != 8000 || got.Bits != 16 ||
		!got.Tagged || got.Title != "清泉" || got.Artist != "溪谷" || got.Album != "山间" || got.DiscNo != 2 || got.TrackNo != 7 ||
		got.AlbumID != localAlbumID("", got.Path, "山间", "林中") || l.Status().Last.Skipped != 0 {
		t.Fatalf("root WMA: %+v, %+v", got, l.Status().Last)
	}
	if raw, err := os.ReadFile(l.File(got.Path)); err != nil || !bytes.Equal(raw, original) {
		t.Fatalf("original changed: %v", err)
	}
	dir := t.TempDir()
	const rel = "现场/03. 流云 - 晨雾.wMa"
	put(t, dir, rel, wmaFile(wmaStream(0x161, 1)))
	extra, err := l.AddFolder(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	scan(t, l, 2)
	second, ok := l.ByPath(extra.Name + "/" + rel)
	if !ok || second.ListRel != rel || second.ListRoot != extra.scope() || l.File(second.Path) != filepath.Join(dir, rel) ||
		second.Title != "晨雾" || second.Artist != "流云" || second.Tagged || second.Cue != nil || second.Format != "wma" {
		t.Fatalf("extra WMA: %+v", second)
	}
	scan(t, l, 2)
	if again, ok := l.ByPath(got.Path); !ok || again.ID != got.ID || l.Status().Last.Added != 0 {
		t.Fatalf("rescan: %+v, %+v", again, l.Status().Last)
	}
}

func TestWMAMeta(t *testing.T) {
	for _, codec := range []uint16{0x160, 0x161, 0x162, 0x163, 0x000a} {
		data := wmaFile(wmaStream(codec, 1))
		reader := bytes.NewReader(data)
		m, err := audio.ReadMeta(reader, ".wma", int64(len(data)))
		if err != nil || m.Duration != 1280*time.Millisecond || m.Kbps != 8 || m.SampleRate != 8000 || m.Bits != 16 {
			t.Errorf("codec %#x: %+v %v", codec, m, err)
		}
		if reader.Len() < 19*90 {
			t.Errorf("codec %#x: read beyond first packet", codec)
		}
	}
	// WAVEFORMATEXTENSIBLE 把编码放在 SubFormat，32 位容器里的有效位深是 24。
	le := binary.LittleEndian
	stream := wmaStream(0xfffe, 1)
	stream = append(stream, make([]byte, 12)...)
	le.PutUint64(stream[16:], uint64(len(stream)))
	le.PutUint32(stream[24+40:], 40)
	wave := stream[24+54:]
	le.PutUint32(wave[4:], 96000)
	le.PutUint16(wave[14:], 32)
	le.PutUint16(wave[16:], 22)
	le.PutUint16(wave[18:], 24)
	pro, _ := hex.DecodeString("6201000000001000800000aa00389b71")
	copy(wave[24:], pro)
	data := wmaFile(stream)
	m, err := audio.ReadMeta(bytes.NewReader(data), ".wma", int64(len(data)))
	if err != nil || m.SampleRate != 96000 || m.Bits != 24 {
		t.Fatalf("extensible WMA: %+v %v", m, err)
	}
}

func TestLocalWMARejectsBadFiles(t *testing.T) {
	le := binary.LittleEndian
	audioStream := wmaStream(0x161, 1)
	video := wmaStream(0x161, 2)
	videoType, _ := hex.DecodeString("c0ef19bc4d5bcf11a8fd00805f5c442b")
	copy(video[24:], videoType)
	nested := wmaObject("cba5e61472c632438399a96952065b5a", make([]byte, 64), video)
	drm := wmaObject("fbb3112223bdd211b4b700a0c955fc6e", make([]byte, 16))
	extDRM := wmaObject("14e68a292226174cb935dae07ee9289c", make([]byte, 8))
	good := wmaFile(audioStream)
	header := int(le.Uint64(good[16:]))
	shortWave := bytes.Clone(audioStream)
	le.PutUint16(shortWave[24+54+16:], 100)
	wrongCodec := wmaStream(0xfffe, 1)
	damaged := func(at int, value uint64) []byte {
		b := bytes.Clone(good)
		le.PutUint64(b[at:], value)
		return b
	}
	bad := map[string][]byte{
		"pretend.wma":      wave(1),
		"short.WMA":        good[:29],
		"truncated.wma":    good[:len(good)-1],
		"headerOnly.wma":   good[:header],
		"oversized.wma":    damaged(16, ^uint64(0)),
		"badObject.wma":    damaged(30+16, 23),
		"shortWave.wma":    wmaFile(shortWave),
		"noSubFormat.wma":  wmaFile(wrongCodec),
		"noDuration.wma":   damaged(30+24+40, 3100*10_000),
		"badPreroll.wma":   damaged(30+24+56, ^uint64(0)),
		"badData.wma":      damaged(header+16, ^uint64(0)),
		"otherFile.wma":    damaged(header+24, 1),
		"badCount.wma":     damaged(header+40, ^uint64(0)),
		"blankPacket.wma":  damaged(header+50+11, 0),
		"mp3.wma":          wmaFile(wmaStream(0x55, 1)),
		"noStream.wma":     wmaFile(wmaExtension()),
		"video.wma":        wmaFile(video),
		"mixed.wma":        wmaFile(audioStream, video),
		"hiddenVideo.wma":  wmaFile(audioStream, wmaExtension(nested)),
		"encrypted.wma":    wmaFile(wmaStream(0x161, 0x8001)),
		"protected.wma":    wmaFile(audioStream, drm),
		"extProtected.wma": wmaFile(audioStream, wmaExtension(extDRM)),
	}
	l, _ := newLib(t, bad)
	scan(t, l, 0)
	r := l.Status().Last
	if len(r.Roots) != 1 || r.Roots[0].Damaged != len(bad) || r.Roots[0].Unreadable != 0 || r.Added != 0 {
		t.Fatalf("damaged WMA: %+v", r)
	}
}

func TestLocalWMAProtectionReport(t *testing.T) {
	stream := wmaStream(0x161, 1)
	protection := wmaObject("fbb3112223bdd211b4b700a0c955fc6e", make([]byte, 16))
	extended := wmaObject("14e68a292226174cb935dae07ee9289c", make([]byte, 8))
	advanced := wmaObject("338505438169e6499b74ad12cb86d58c", make([]byte, 16))
	// 标签内即使有保护对象的字节也不算加密。跳过标签后仍须核对所有 ASF 对象。
	tag := append([]byte("ID3\x03\x00\x00\x00\x00\x00"), byte(len(protection)))
	tag = append(tag, protection...)
	l, _ := newLib(t, map[string][]byte{
		"test.WMA":   append(bytes.Clone(tag), taggedWMA()...),
		"flag.wma":   append(bytes.Clone(tag), wmaFile(wmaStream(0x161, 0x8001))...),
		"drm.wma":    wmaFile(stream, protection),
		"ext.wma":    wmaFile(stream, wmaExtension(extended)),
		"adv.wma":    wmaFile(stream, wmaExtension(advanced)),
		"broken.wma": append(bytes.Clone(tag), []byte("truncated")...),
	})
	scan(t, l, 1)
	row, ok := l.ByPath("test.WMA")
	if !ok || row.Title != "清泉" || row.Artist != "溪谷" || row.Album != "山间" || row.TrackNo != 7 ||
		row.DiscNo != 2 || row.DurationMS != 1280 || row.SampleRate != 8000 {
		t.Fatalf("leading ID3: %+v", row)
	}
	root := l.Status().Last.Roots[0]
	if root.EncryptedWMA != 4 || root.Damaged != 5 || root.Unreadable != 0 || len(root.Samples) != 5 {
		t.Fatalf("protection must be counted separately within the legacy total: %+v", root)
	}
}

func TestLocalWMAReadFailureAndReplacement(t *testing.T) {
	const name = "清泉.wma"
	l, dir := newLib(t, map[string][]byte{name: taggedWMA()})
	scan(t, l, 1)
	before, _ := l.ByPath(name)
	put(t, dir, name, []byte("broken"))
	read := readAudioFile
	t.Cleanup(func() { readAudioFile = read })
	readAudioFile = func(p, ext string) (audio.Meta, error) {
		return audio.Meta{}, &os.PathError{Op: "read", Path: p, Err: syscall.EIO}
	}
	scan(t, l, 1)
	if after, ok := l.ByPath(name); !ok || after.ID != before.ID || l.Status().Last.Roots[0].Unreadable != 1 {
		t.Fatalf("temporary I/O error: %+v, %+v", after, l.Status().Last)
	}
	readAudioFile = read
	scan(t, l, 0)
	if r := l.Status().Last; r.Removed != 1 || r.Roots[0].Damaged != 1 {
		t.Fatalf("invalid replacement: %+v", r)
	}
}

func TestLocalWMASeparateFromCue(t *testing.T) {
	whole := wmaFile(wmaStream(0x161, 1))
	wmaSheet := []byte(strings.Replace(sheet, "disc.flac", "disc.wma", 1))
	l, dir := newLib(t, map[string][]byte{
		"A/disc.WMA": whole, "A/disc.wav": wave(3), "A/disc.cue": wmaSheet,
		"B/disc.wma": whole, "B/disc.wav": wave(3), "B/disc.cue": []byte(sheet),
	})
	scan(t, l, 5)
	for _, path := range []string{"A/disc.WMA", "A/disc.wav", "B/disc.wma"} {
		if r, ok := at(l, path); !ok || r.Cue != nil || r.Path != path {
			t.Fatalf("%s should stay whole: %+v", path, r)
		}
	}
	// 即使 WMA 移走，A 的切点也不能套到同名 WAV。B 的 WAV 仍可正常分轨。
	if err := os.Remove(filepath.Join(dir, "A/disc.WMA")); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 4)
	cuts := 0
	for _, r := range l.index().rows {
		if r.Cue != nil {
			if r.Cue.Local == nil || r.Cue.Local.Path != "B/disc.wav" {
				t.Fatalf("unexpected split: %+v", r)
			}
			cuts++
		}
	}
	if cuts != 2 {
		t.Fatalf("WAV cuts: %d", cuts)
	}
}
