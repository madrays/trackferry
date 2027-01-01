package main

import (
	"context"
	"errors"
	"time"

	"trackferry/internal/cache"
	"trackferry/internal/logx"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/subsonic"
	"trackferry/internal/takeover"
)

// 本机播放器和音箱都从已选好的版本留存。取流后来源可能已停用或移除，
// 到真正保存时再查一次。作为找歌来源的 Subsonic 须单独允许留存。
func configureSongKeeper(ctx context.Context, d *takeover.Dispatcher, kept *cache.Cache, sources *online.Service, servers *subsonic.Manager) {
	if kept == nil {
		return
	}
	allowed := func(source string) bool {
		return sources.Enabled(source) && (!sources.Shapes(source) || servers.Keeps(source))
	}
	d.Skipped = func(rt *routing.Route, why string) {
		c := rt.Found().Candidate
		if allowed(c.Source) {
			kept.Skipped(c.Title, why)
		}
	}
	d.Keep = func(rt *routing.Route) {
		if !allowed(rt.Found().Candidate.Source) {
			return
		}
		log := d.Log
		defer logx.Recover(log, "缓存")
		kctx, cancel := context.WithTimeout(ctx, 10*time.Minute)
		defer cancel()
		f := rt.Found()
		form := ""
		open := sources.Opener(f)
		original := false
		if sources.Shapes(f.Candidate.Source) {
			form = "mp3"
			if servers.KeepsOriginal(f.Candidate.Source) && cache.Keeps(f.Candidate.Format) {
				form = f.Candidate.Format
				original = true
			}
			open = sources.OpenerFor(f, online.Player{Format: form, Original: original})
		}
		err := kept.Keep(kctx, f, rt.Asked(), open, form)
		if original && (errors.Is(err, cache.ErrFetch) || errors.Is(err, cache.ErrNotForm) || errors.Is(err, cache.ErrTooBig)) {
			err = kept.Keep(kctx, f, rt.Asked(), sources.OpenerFor(f, online.Player{Format: "mp3"}), "")
		}
		if err != nil && ctx.Err() == nil {
			log.Warn("缓存　没有存下", "音频", rt.Label(), "原因", cache.Reason(err))
		}
	}
}
