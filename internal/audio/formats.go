package audio

import "strings"

// These originals need a compatibility copy unless the receiver explicitly
// accepts their format. Keep these separate from generic cast/test formats.
type fileFormat struct {
	mime     string
	lossless bool
}

var extended = map[string]fileFormat{
	"alac":    {"audio/mp4", true},
	"ape":     {"audio/x-ape", true},
	"wv":      {"audio/x-wavpack", true},
	"aiff":    {"audio/aiff", true},
	"aif":     {"audio/aiff", true},
	"opus":    {"audio/ogg", false},
	"dsf":     {"audio/x-dsf", true},
	"dff":     {"audio/x-dff", true},
	"mpc":     {"audio/x-musepack", false},
	"tta":     {"audio/x-tta", true},
	"tak":     {"audio/x-tak", true},
	"dts":     {"audio/vnd.dts", false},
	"dts-wav": {"audio/vnd.dts", false},
	"oga":     {"audio/ogg", false},
}

// ExtendedFormat normalizes a suffix or a server's format/codec name.
func ExtendedFormat(name string) string {
	f := strings.TrimPrefix(strings.ToLower(strings.TrimSpace(name)), ".")
	switch f {
	case "wavpack":
		return "wv"
	case "mpc7", "mpc8", "musepack", "musepack7", "musepack8":
		return "mpc"
	case "dsdiff":
		return "dff"
	}
	if _, ok := extended[f]; ok {
		return f
	}
	return ""
}

// ALAC inside an existing M4A retains the original playback policy.
func Compatibility(format string) bool { return format != "alac" && extended[format].mime != "" }
func CompatibilityFile(format, path string) bool {
	return Compatibility(format) || format == "alac" && (strings.HasSuffix(strings.ToLower(path), ".alac") || strings.HasSuffix(strings.ToLower(path), ".strm"))
}

func OriginalType(ext string) string { return extended[ExtendedFormat(ext)].mime }

func Lossless(format string) bool {
	switch format {
	case "flac", "wav", "alac":
		return true
	}
	return extended[format].lossless
}
