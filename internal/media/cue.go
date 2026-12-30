package media

// CueSource describes the listed source file before conversion. For CUE
// tracks, size and rate belong to the album and no cut points are available.
type CueSource struct {
	Scope      string
	Format     string
	Size       int64
	Rate, Bits int
	DeclaredMS int64
	DTS        bool `json:",omitempty"`
	WMA        bool `json:",omitempty"`
}

// Standalone songs use the verified MP3 path without belonging to a CUE sheet.
func (s CueSource) Standalone() bool { return s.DTS || s.WMA }

// Cue is kept only for verified songs. A new scan generation gets its own
// cache key. Version identifies the actual audio, even across evictions.
type Cue struct {
	Source    CueSource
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
