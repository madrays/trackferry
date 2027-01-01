package stream

import (
	"bytes"
	"context"
	"errors"
	"net/http"
	"os"
	"os/exec"
	"time"

	"trackferry/internal/audio"
)

// A music file or an untrusted STRM body must not open a nested playlist.
// These are demuxers, not individual decoders (DFF uses iff).
const musicDemuxers = "ape,wv,aiff,ogg,dsf,iff,mpc,mpc8,tta,tak,dts,wav,mov,mp4,m4a,3gp,3g2,mj2"

// Only keep bounded metadata. Drain the rest to avoid blocking the decoder.
type probeBuffer struct {
	buf   bytes.Buffer
	limit int
}

func (b *probeBuffer) Write(p []byte) (int, error) {
	b.buf.Write(p[:min(len(p), b.limit-b.buf.Len())])
	return len(p), nil
}

func (m *MP3) probe(ctx context.Context, p string, picture bool) ([]byte, []byte, error) {
	if m == nil || m.FFmpeg == "" {
		return nil, nil, ErrNoConverter
	}
	if f, err := os.Open(p); err != nil {
		return nil, nil, err
	} else {
		f.Close()
	}
	select {
	case m.slot <- struct{}{}:
		defer func() { <-m.slot }()
	case <-ctx.Done():
		return nil, nil, ctx.Err()
	}
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	// ffmetadata carries tags without a packet stream. Check the mapped audio
	// or picture stream so that an empty media file still fails the probe.
	args := []string{"-hide_banner", "-nostats", "-nostdin", "-xerror", "-abort_on", "empty_output_stream", "-protocol_whitelist", "file", "-format_whitelist", musicDemuxers, "-i", p}
	if picture {
		args = append(args, "-map", "0:v:0", "-frames:v", "1", "-c:v", "copy", "-f", "image2pipe", "pipe:1")
	} else {
		args = append(args, "-map", "0:a:0", "-frames:a", "1", "-f", "null", "-", "-map_metadata", "0:s:a:0", "-map_metadata", "0", "-f", "ffmetadata", "pipe:1")
	}
	cmd := exec.CommandContext(ctx, m.FFmpeg, args...)
	out, info := &probeBuffer{limit: 8 << 20}, &probeBuffer{limit: 1 << 20}
	cmd.Stdout, cmd.Stderr = out, info
	err := cmd.Run()
	if ctx.Err() != nil {
		err = ctx.Err()
	}
	return out.buf.Bytes(), info.buf.Bytes(), err
}

func (m *MP3) Inspect(ctx context.Context, path string) (audio.Meta, string, error) {
	tags, details, err := m.probe(ctx, path, false)
	if err != nil {
		return audio.Meta{}, "", err
	}
	meta, words := audio.ProbeTags(tags, details)
	return meta, words, nil
}

func (m *MP3) Picture(ctx context.Context, path string) (string, []byte, error) {
	data, _, err := m.probe(ctx, path, true)
	if err != nil || len(data) >= 8<<20 {
		return "", nil, errors.Join(audio.ErrNoPicture, err)
	}
	mime := http.DetectContentType(data)
	switch mime {
	case "image/jpeg", "image/png", "image/webp", "image/gif":
		return mime, data, nil
	}
	return "", nil, audio.ErrNoPicture
}
