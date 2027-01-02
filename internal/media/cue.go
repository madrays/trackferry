package media

import "errors"

var ErrCueLength = errors.New("飞牛返回的音频与这首歌的时长相差太大，暂时不能播放")

// CueSource describes the listed source file before conversion. For CUE
// tracks, size and rate belong to the album and no cut points are available.
type CueSource struct {
	Scope      string
	Format     string
	Size       int64
	Rate, Bits int
	DeclaredMS int64
	DTS        bool `json:",omitempty"` // standalone DTS, never set for a virtual cut
}

// A listed Feiniu cut has a CacheID but no Version or Size until the first
// request measures it. Version always identifies finished audio, never a promise.
type Cue struct {
	Source    CueSource
	DTSFile   string `json:",omitempty"` // unique standalone file in a stable listing
	CacheID   string
	Version   string
	MissingMS int64
	Local     *Local `json:"Local,omitempty"`
}

// FLACTags keeps only the extra CUE metadata needed to rebuild VORBIS_COMMENT.
type FLACTags struct {
	AlbumArtist string `json:"AlbumArtist,omitempty"`
	Date        string `json:"Date,omitempty"`
	Genre       string `json:"Genre,omitempty"`
}

// Local describes only a sample interval. The frame index belongs to the album.
type Local struct {
	Path                       string
	Size, Modified, Start, End int64
	WAV                        *WAV      `json:"WAV,omitempty"`
	FLAC                       *FLACTags `json:"FLAC,omitempty"`
	Sheet                      string
}

// OriginalFormat names the capability needed to play this file. Older
// clients support bare DTS but send RIFF straight to their PCM player.
func (c *Cue) OriginalFormat() string {
	if c == nil || c.DTSFile == "" {
		return ""
	}
	return c.DTSFormat()
}

// DTSFormat identifies the source even when the current listing does not
// permit originals. A previous client snapshot may still ask for one.
func (c *Cue) DTSFormat() string {
	if c == nil || !c.Source.DTS || c.Local != nil {
		return ""
	}
	switch c.Source.Format {
	case "wav":
		return "dts-wav"
	case "dts":
		return "dts"
	}
	return ""
}

// OriginalID ties a negotiated format to the exact source, even when two
// accounts list the same path and creation time under the same GUID.
func (c *Cue) OriginalID() string {
	return c.Source.Scope + ":" + c.DTSFile
}
