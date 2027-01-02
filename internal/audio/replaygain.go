package audio

import (
	"math"
	"strconv"
	"strings"
)

// ReplayGain 只保留文件明确给出的值。零分贝是有效增益，峰值是相对满幅的线性值。
type ReplayGain struct {
	TrackGain *float64 `json:"replay_gain_db,omitempty"`
	TrackPeak *float64 `json:"replay_peak,omitempty"`
	AlbumGain *float64 `json:"replay_album_gain_db,omitempty"`
	AlbumPeak *float64 `json:"replay_album_peak,omitempty"`
}

func (g *ReplayGain) Tag(key, text string) {
	var field **float64
	switch strings.ToUpper(strings.TrimSpace(key)) {
	case "REPLAYGAIN_TRACK_GAIN":
		field = &g.TrackGain
	case "REPLAYGAIN_TRACK_PEAK":
		field = &g.TrackPeak
	case "REPLAYGAIN_ALBUM_GAIN":
		field = &g.AlbumGain
	case "REPLAYGAIN_ALBUM_PEAK":
		field = &g.AlbumPeak
	default:
		return
	}
	peak := field == &g.TrackPeak || field == &g.AlbumPeak
	value := strings.Trim(text, "\x00\ufeff \t\r\n")
	if !peak {
		value = strings.TrimSpace(strings.TrimSuffix(strings.ToLower(value), "db"))
	}
	n, err := strconv.ParseFloat(value, 64)
	if err != nil || math.IsNaN(n) || math.IsInf(n, 0) || peak && n <= 0 || !peak && math.Abs(n) > 100 {
		return
	}
	*field = &n
}
