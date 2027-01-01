package audio

import (
	"bytes"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var (
	probeDuration = regexp.MustCompile(`(?m)^  Duration: ([0-9]+):([0-9]+):([0-9]+)\.([0-9]{2}),`)
	probeAudio    = regexp.MustCompile(`(?m)^\s*Stream #0:[^\n]*?Audio: ([^,]+), ([0-9]+) Hz, ([^,\n]+)([^\n]*)`)
	probeBits     = regexp.MustCompile(`\(([0-9]+) bit\)|\bs(16|24|32)p?\b`)
)

// ProbeTags reads ffmpeg's escaped ffmetadata output. Its diagnostic stream
// supplies optional source properties only, never the selection of a file.
func ProbeTags(tags, details []byte) (Meta, string) {
	var m Meta
	var words lyricPick
	for line := range strings.SplitSeq(strings.ReplaceAll(string(tags), "\\\n", "\x00"), "\n") {
		key, v, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		v = strings.NewReplacer("\x00", "\n", `\=`, "=", `\;`, ";", `\#`, "#", `\\`, `\`).Replace(v)
		switch strings.ToLower(key) {
		case "title":
			m.Title = clean(v)
		case "artist":
			m.Artist = clean(v)
		case "album":
			m.Album = clean(v)
		case "album_artist", "albumartist":
			m.AlbumArtist = clean(v)
		case "track", "tracknumber":
			m.TrackNo = parseSlashInt(v)
		case "disc", "discnumber":
			m.DiscNo = parseSlashInt(v)
		default:
			if p := lyricField(key); p > 0 {
				words.add(v, p)
			}
		}
	}
	details, _, _ = bytes.Cut(details, []byte("Output #"))
	m.Picture = bytes.Contains(details, []byte("(attached pic)"))
	num := func(n string) int { v, _ := strconv.Atoi(n); return v }
	if d := probeDuration.FindStringSubmatch(string(details)); d != nil {
		m.Duration = time.Duration(((num(d[1])*60+num(d[2]))*60+num(d[3]))*100+num(d[4])) * 10 * time.Millisecond
	}
	if a := probeAudio.FindStringSubmatch(string(details)); a != nil {
		m.SampleRate = num(a[2])
		if strings.HasPrefix(a[1], "dsd_") {
			m.Bits = 1
			m.SampleRate *= 8
		} else if bits := probeBits.FindAllStringSubmatch(a[4], -1); len(bits) > 0 {
			b := bits[len(bits)-1]
			m.Bits = num(b[1] + b[2])
		}
	}
	return m, words.text
}
