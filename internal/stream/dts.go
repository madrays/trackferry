package stream

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"trackferry/internal/media"
)

// VerifiedDTS shares the transfer, budget and per-descriptor validator of
// compatibility copies. A player never sees the upstream response directly.
func (m *MP3) VerifiedDTS(ctx context.Context, version, format string, size int64, duration time.Duration, open Opener) (media.Reader, string, error) {
	if size <= 0 || size > 4<<30 || (format != "dts" && format != "dts-wav") {
		return nil, "", errOriginalChanged
	}
	key := copyKeyPrefix + version + "#dts"
	validator := m.compatCopy(key, 0, OriginalFile{Size: size, Duration: duration, Format: format})
	path, err := m.Make(ctx, key, func(job context.Context, tmp string) error {
		resp, err := open(job, "")
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent ||
			resp.ContentLength >= 0 && resp.ContentLength != size {
			return io.ErrUnexpectedEOF
		}
		if ranges := resp.Header.Values("Content-Range"); resp.StatusCode == http.StatusPartialContent || len(ranges) > 0 {
			if len(ranges) != 1 || !strings.EqualFold(ranges[0], fmt.Sprintf("bytes 0-%d/%d", size-1, size)) {
				return io.ErrUnexpectedEOF
			}
		}
		f, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		n, err := io.Copy(f, io.LimitReader(resp.Body, size+1))
		closeErr := f.Close()
		if err != nil {
			return err
		}
		if closeErr != nil {
			return closeErr
		}
		if n != size {
			return io.ErrUnexpectedEOF
		}
		return validator.validate(tmp, false)
	}, nil)
	if err != nil {
		return nil, "", err
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, "", err
	}
	tag, err := validator.etag(f)
	if err != nil {
		f.Close()
		return nil, "", err
	}
	return f, tag, nil
}
