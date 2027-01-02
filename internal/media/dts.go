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

const DTSProbeSize = 16 << 10

// DTSWaveOffset is shared by folder scans, CUE protection and playback.
// The RIFF data must describe stereo PCM16. A lone sync word can occur
// in ordinary samples, so require a second valid header at a frame boundary.
func DTSWaveOffset(format, prefix []byte, size int64) int {
	if len(format) < 16 || le.Uint16(format[2:]) != 2 || le.Uint16(format[12:]) != 4 || le.Uint16(format[14:]) != 16 {
		return -1
	}
	switch le.Uint16(format) {
	case 1:
	case 0xfffe:
		if len(format) < 40 || le.Uint16(format[16:]) != 22 ||
			(le.Uint16(format[18:]) != 0 && le.Uint16(format[18:]) != 16) ||
			!bytes.Equal(format[24:40], []byte{1, 0, 0, 0, 0, 0, 16, 0, 128, 0, 0, 170, 0, 56, 155, 113}) {
			return -1
		}
	default:
		return -1
	}
	prefix = prefix[:min(len(prefix), DTSProbeSize)]
	for start := 0; start+12 <= len(prefix); start++ {
		h := prefix[start:]
		length, samples, rate := dtsFrame(h)
		if rate == 0 || length+12 > len(h) {
			continue
		}
		next := length
		for next < len(h) && h[next] == 0 {
			next++
		}
		if next-length > dtsPadding(length, samples) || next+12 > len(h) || !bytes.Equal(h[:4], h[next:next+4]) {
			continue
		}
		n, _, hz := dtsFrame(h[next:])
		if rate == hz && int64(start+next+n) <= size {
			return start
		}
	}
	return -1
}

// Each PCM16 stereo slot holds four bytes per sample. Only its unused
// space can be padding. A whole zeroed frame is a hole, not alignment.
func dtsPadding(length, samples int) int { return max(0, samples*4-length) }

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
	// The first two 14-bit words contain only 28 bits of the sync word.
	// Check the third word before discarding its packing bits, as FFmpeg does.
	if width == 14 && order.Uint16(header[4:])&0xfff0 != 0x07f0 {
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
	if size < 96 || samples%256 != 0 || fields>>32&31 != 31 || fields>>4&63 >= 10 {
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
	var format []byte
	n := size
	if wave {
		var head [8]byte
		if _, err := src.ReadAt(head[:], 0); err != nil || string(head[:4]) != "RIFF" || int64(le.Uint32(head[4:]))+8 != size {
			return invalidDTS
		}
		w, err := waveLayout(src, size)
		if err != nil || w.Data > DTSProbeSize || w.Align != 4 || w.Float || w.Bits != 16 {
			return invalidDTS
		}
		format = w.Format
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
		prefix, _ := r.Peek(int(min(n, DTSProbeSize)))
		start := DTSWaveOffset(format, prefix, n)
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
		if wave {
			// Only a pure-zero suffix may extend beyond this frame's slot.
			padding := int64(0)
			for n > 0 {
				b, err := r.Peek(int(min(n, DTSProbeSize)))
				if err != nil {
					return err
				}
				zeros := len(b) - len(bytes.TrimLeft(b, "\x00"))
				r.Discard(zeros)
				padding += int64(zeros)
				n -= int64(zeros)
				if zeros < len(b) {
					break
				}
			}
			if n > 0 && padding > int64(dtsPadding(length, frames)) {
				return invalidDTS
			}
		}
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
