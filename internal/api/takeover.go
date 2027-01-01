package api

import (
	"context"
	"errors"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"trackferry/internal/diagnosis"
	"trackferry/internal/library"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
	"trackferry/internal/xiaomi"
)

// Both speaker tests use the same per-device choice as a song sent from the library.
func (s *Server) speakerTestSong(ctx context.Context, d store.Device, t store.TrackRow) (*stream.Handle, bool, error) {
	label := strings.Trim(t.Artist+" - "+t.Title, " -")
	dur := time.Duration(t.DurationMS) * time.Millisecond
	var view library.SyncSnapshot
	if s.Library != nil {
		view = s.Library.Snapshot()
	}
	t, err := view.OutputCopy(t, s.Stream.PushError)
	if err != nil {
		return nil, false, err
	}
	if stream.NeedsCopy(t) {
		h, err := takeover.RequiredMP3(ctx, s.Stream, t, label)
		return h, err == nil, err
	}
	if takeover.PlainWMA(t) {
		if d.WMAMP3 {
			h, err := takeover.WMAAsMP3(ctx, s.Stream, t.Path, label, dur)
			return h, err == nil, err
		}
	} else if (t.Cue == nil || t.Cue.Local != nil) && xiaomi.WantsMP3(d.Hardware, d.MP3, d.MP3Off) {
		c, cancel := context.WithTimeout(ctx, 90*time.Second)
		h, err := s.Stream.SongMP3(c, t.Path, label, dur)
		cancel()
		if err == nil {
			return h, true, nil
		}
		if !errors.Is(err, stream.ErrNotLossless) && !errors.Is(err, stream.ErrNoConverter) {
			s.Log.Warn("转码　测试音频没转成，改放原文件", "音箱", d.Name, "原因", err)
		}
	}
	h, err := s.Stream.Song(t.Path, label, dur)
	return h, false, err
}

func (s *Server) randomSpeakerTestSong() (store.TrackRow, error) {
	if s.Library != nil && s.Library.Size() > 0 {
		m, _ := s.Library.Random()
		return m.TrackRow, nil
	}
	rel, err := s.Stream.RandomFile()
	return store.TrackRow{Path: rel, Format: strings.TrimPrefix(strings.ToLower(filepath.Ext(rel)), ".")}, err
}

// takeoverTest interrupts Xiao AI on one speaker and plays a test sound through the same
// loop a real takeover uses. It works while the
// takeover mode itself is still locked; it only needs the speaker to be enabled.
func (s *Server) takeoverTest(w http.ResponseWriter, r *http.Request) {
	r = r.WithContext(takeover.PlaybackRequest(r.Context()))
	if s.Engine == nil || s.Stream == nil {
		writeError(w, http.StatusServiceUnavailable, "unavailable", "这个版本没有接管功能")
		return
	}
	var req struct {
		Source  string `json:"source"` // tone | library | track
		TrackID int64  `json:"track_id"`
		RunID   int64  `json:"run_id"`
		Action  string `json:"action"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	if req.Source != "tone" && req.Source != "library" && req.Source != "track" && req.Source != "check" {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 tone、library、track 或 check")
		return
	}
	d, ok := s.target(w, r)
	if !ok {
		return
	}
	var original *diagnosis.Report
	var checked chan *diagnosis.Report
	saveCheck := func(c *diagnosis.Report) {
		if err := s.Store.SaveRecheck(context.WithoutCancel(r.Context()), req.RunID, c); err != nil {
			writeError(w, 500, "internal", "复测结果未写入原记录")
			return
		}
		original.Check = c
		writeJSON(w, 200, original.Complete())
	}
	if req.Source == "check" {
		prev, err := s.Store.Run(r.Context(), req.RunID)
		original = prev.Diagnosis
		if err != nil || prev.DeviceID != d.DeviceID || original == nil || req.Action != original.Action {
			writeError(w, 409, "no_run", "这条记录和复测操作不匹配")
			return
		}
		switch req.Action {
		case "probe":
			base := s.Stream.Base()
			if original.Route != "" {
				base = s.Stream.BaseFor(original.Route)
			}
			_, check := probeAddress(r.Context(), base)
			saveCheck(check)
			return
		case "tone":
			req.Source = "tone"
		case "mp3":
			req.Source, req.TrackID = "track", original.TrackID
		default:
			writeError(w, 400, "bad_action", "这条记录没有复测操作")
			return
		}
		checked = make(chan *diagnosis.Report, 1)
	}
	var h *stream.Handle
	var err error
	var song *store.Song
	kind := "test"
	length := time.Duration(0) // only the tone is stopped by the clock
	var t store.TrackRow
	convertedMP3 := false
	if req.Source == "tone" {
		if h, err = s.Stream.ToneFor(xiaomi.WantsMP3(d.Hardware, d.MP3, d.MP3Off)); err == nil {
			length = h.Duration
		}
	} else if req.Source == "track" {
		ok = false
		if s.Library != nil {
			t, ok = s.Library.Track(req.TrackID)
		}
		if !ok {
			writeError(w, http.StatusNotFound, "no_track", "曲库里没有这首歌了")
			return
		}
		if checked != nil {
			if !s.Stream.FFmpeg() && (!s.Stream.CanDelegate(t.Path) || !s.serverMP3()) {
				saveCheck(diagnosis.NoConverter())
				return
			}
			d.MP3, d.MP3Off = true, false
		} else {
			kind = "push"
			song = &store.Song{TrackID: t.ID, Title: t.Title, Artist: t.Artist, Album: t.Album, Cover: t.Cover, DurationMS: t.DurationMS}
		}
	} else {
		t, err = s.randomSpeakerTestSong()
	}
	if req.Source != "tone" && err == nil {
		h, convertedMP3, err = s.speakerTestSong(r.Context(), d, t)
		if checked != nil {
			if err != nil || !convertedMP3 {
				saveCheck(diagnosis.Conversion("同一首歌未生成 MP3，未向音箱发送原件。"))
				return
			}
			if err := s.Store.SetDeviceMP3(r.Context(), d.DeviceID, true); err != nil {
				writeError(w, 500, "internal", "未保存无损转 MP3 开关")
				return
			}
		}
		if song != nil {
			song.MP3 = convertedMP3
		}
	}
	if err != nil {
		writeError(w, http.StatusConflict, "no_audio", "准备测试音频失败："+err.Error())
		return
	}
	if song != nil && s.Dispatcher != nil {
		unlock, err := s.Dispatcher.LockPlayback(r.Context(), d.DeviceID, nil)
		if err != nil {
			writeError(w, http.StatusConflict, "no_audio", err.Error())
			return
		}
		defer unlock()
	}
	if song != nil && s.Played != nil {
		s.Played(d.DeviceID, song.Title, song.Artist, song.TrackID)
	}
	tr := s.Live.Begin(live.Flow{Kind: kind, DeviceID: d.DeviceID, Device: firstNonEmpty(d.Alias, d.Name), Said: h.Label})
	takeover.Follow(h, tr)
	var ended func(takeover.End)
	var release func()
	if song != nil && s.Dispatcher != nil {
		ended = s.Dispatcher.After(d.DeviceID, d.Hardware, song.TrackID, nil, true)
		h.HoldReplays()
		release = h.Release
	}
	track := takeover.Track{Original: t, URL: h.URL, Label: h.Label, Fetched: h.Fetched(), Restarted: h.Restarted(), Release: release, Duration: length,
		Length: h.Duration, Lost: h.Lost, Resume: takeover.RoutedResumer(h, tr, s.Store, d.DeviceID, s.Stream), ResumeWait: h.ResumeWait(), Seekable: h.Seekable(), MP3: convertedMP3, WMA: takeover.PlainWMA(t)}
	takeover.ApplyTrackRoute(&track, h, d, s.Stream)
	run, err := s.Engine.Start(r.Context(), takeover.Request{DeviceID: d.DeviceID, Hardware: d.Hardware, Kind: kind, Trace: tr, Song: song, Ended: ended,
		Track: track, Checked: checked})
	if err != nil {
		tr.Done("没能开始接管")
		writeError(w, http.StatusInternalServerError, "internal", err.Error())
		return
	}
	s.Log.Info("接管　开始测试", "音箱", d.Name, "音频", req.Source, "记录", run.ID)
	if checked != nil {
		saveCheck(<-checked)
		return
	}
	run.DeviceName = firstNonEmpty(d.Alias, d.Name)
	writeJSON(w, http.StatusAccepted, run)
}

func (s *Server) takeoverRuns(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	limit, _ := strconv.Atoi(q.Get("limit"))
	var runs []store.TakeoverRun
	var err error
	if dev := q.Get("device_id"); dev != "" {
		runs, err = s.Store.DeviceRuns(r.Context(), dev, limit)
	} else if q.Get("keep_requests") == "1" {
		runs, err = s.Store.RunsKeepingRequests(r.Context(), limit)
	} else {
		runs, err = s.Store.Runs(r.Context(), limit)
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, "internal", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"runs": runs, "stream_ready": s.Stream != nil && s.Stream.Ready() == nil})
}

func firstNonEmpty(v ...string) string {
	for _, x := range v {
		if x != "" {
			return x
		}
	}
	return ""
}
