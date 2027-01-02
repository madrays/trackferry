package media

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"time"
)

var invalidDTS = errors.New("DTS 音频帧不完整或格式不符")

// A DTS-CD looks like PCM to a WAV player. Share all four core sync words
// between the CUE guard, folder detection and original-file validation.
var dtsSync = [...]string{"\x7f\xfe\x80\x01", "\xfe\x7f\x01\x80", "\x1f\xff\xe8\x00", "\xff\x1f\x00\xe8"}

func DTSOffset(prefix []byte) int {
	first := -1
	for _, sync := range dtsSync {
		if off := bytes.Index(prefix, []byte(sync)); off >= 0 && (first < 0 || off < first) {
			first = off
		}
	}
	return first
}

// The core header counts bytes in the 16-bit representation even when
// each physical word carries only 14 data bits. Do not use nominal bitrate.
func dtsFrame(header []byte) (size, samples, rate int) {
	var order binary.ByteOrder = binary.BigEndian
	width := 16
	switch string(header[:4]) {
	case dtsSync[0]:
	case dtsSync[1]:
		order = binary.LittleEndian
	case dtsSync[2]:
		width = 14
	case dtsSync[3]:
		width, order = 14, binary.LittleEndian
	default:
		return 0, 0, 0
	}
	var fields uint64
	for i := 0; i < 12; i += 2 {
		fields = fields<<width | uint64(order.Uint16(header[i:]))&((1<<width)-1)
	}
	// After the sync, frame type, deficit count and CRC flag come
	// NBLKS (7), FSIZE (14), AMODE (6) and SFREQ (4).
	fields >>= 6*width - 70
	rate = [...]int{0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 0, 0}[fields&15]
	samples = (int(fields>>24&127) + 1) * 32
	size = int(fields>>10&16383) + 1
	if size < 96 || samples < 192 {
		return 0, 0, 0
	}
	if width == 14 {
		size = (size*8 + 13) / 14 * 2
	}
	return size, samples, rate
}

// CheckDTS requires complete consecutive frames for the measured song,
// including a known missing MP3 tail. Never accept PCM or an entire album
// on the strength of a matching extension, a sync word or a byte count.
func CheckDTS(src io.ReaderAt, size int64, wave bool, duration time.Duration) error {
	var off int64
	n := size
	if wave {
		var head [8]byte
		if _, err := src.ReadAt(head[:], 0); err != nil || string(head[:4]) != "RIFF" || int64(le.Uint32(head[4:]))+8 != size {
			return invalidDTS
		}
		w, err := waveLayout(src, size)
		if err != nil || w.Data > 16384 || w.Align != 4 || w.Float || w.Bits != 16 {
			return invalidDTS
		}
		off, n = w.Data, w.Samples*w.Align
		// A second data chunk, concatenated RIFF or unexplained suffix
		// cannot be counted as metadata for this song.
		for pos := off + n; pos < size; {
			if _, err := src.ReadAt(head[:], pos); err != nil {
				return invalidDTS
			}
			switch string(head[:4]) {
			case "LIST", "id3 ", "ID3 ", "JUNK", "PAD ":
			default:
				return invalidDTS
			}
			length := int64(le.Uint32(head[4:]))
			pos += 8 + length + length%2
			if pos > size {
				return invalidDTS
			}
		}
	}
	r := bufio.NewReaderSize(io.NewSectionReader(src, off, n), 32768)
	if wave {
		prefix, _ := r.Peek(int(min(n, 16384)))
		start := DTSOffset(prefix)
		if start < 0 || len(bytes.Trim(prefix[:start], "\x00")) != 0 {
			return invalidDTS
		}
		r.Discard(start)
		n -= int64(start)
	}
	var count, rate int
	var samples int64
	for n > 0 {
		head, err := r.Peek(12)
		if err != nil {
			return invalidDTS
		}
		length, frames, hz := dtsFrame(head)
		if length == 0 || int64(length) > n || hz == 0 || rate != 0 && rate != hz {
			return invalidDTS
		}
		if _, err := r.Discard(length); err != nil {
			return err
		}
		count++
		rate, samples = hz, samples+int64(frames)
		n -= int64(length)
	}
	if count < 2 || duration <= 0 {
		return invalidDTS
	}
	got := time.Duration(samples*1000/int64(rate)) * time.Millisecond
	if (got - duration).Abs() > min(150*time.Millisecond, duration/3) {
		return ErrCueLength
	}
	return nil
}
