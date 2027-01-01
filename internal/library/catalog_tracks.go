package library

import (
	"bytes"
	"cmp"
	"iter"
	"slices"
	"sync"

	"golang.org/x/text/collate"
	"golang.org/x/text/language"

	"trackferry/internal/listrules"
	"trackferry/internal/store"
)

// TrackPageSize is a page of 「全部歌曲」: the same on every screen (design/list-rules.json), whatever
// a client asks for.
func TrackPageSize(int) int {
	return listrules.LibraryPage
}

// trackOrder holds positions in index.rows, not copies: a library of tens of thousands of
// songs keeps one int32 per song and order, and a page copies only its fifty rows.
type trackOrder struct {
	byAdded, byName func() []int32
}

// Each order is built on its own first request. The default page needs no collation keys.
func trackOrderFor(rows []store.TrackRow) trackOrder {
	positions := func() []int32 {
		all := make([]int32, len(rows))
		for i := range all {
			all[i] = int32(i)
		}
		return all
	}
	byAdded := sync.OnceValue(func() []int32 {
		all := positions()
		slices.SortFunc(all, func(a, b int32) int {
			return cmp.Or(cmp.Compare(rows[b].AddedMS, rows[a].AddedMS), cmp.Compare(rows[b].ID, rows[a].ID), cmp.Compare(a, b))
		})
		return all
	})
	byName := sync.OnceValue(func() []int32 {
		order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
		var buf collate.Buffer
		keys := make([][]byte, len(rows))
		for i, t := range rows {
			keys[i] = append([]byte(nil), order.KeyFromString(&buf, t.Title)...)
			buf.Reset()
		}
		all := positions()
		slices.SortStableFunc(all, func(a, b int32) int {
			if n := bytes.Compare(keys[a], keys[b]); n != 0 {
				return n
			}
			return cmp.Compare(rows[a].ID, rows[b].ID)
		})
		return all
	})
	return trackOrder{byAdded: byAdded, byName: byName}
}

func (x *index) trackPositions(sort string) []int32 {
	if sort == "name" {
		return x.tracks.byName()
	}
	return x.tracks.byAdded()
}

// CatalogRows goes through every song in the order CatalogTracks pages through them.
func (v SyncSnapshot) CatalogRows(sort string) iter.Seq[store.TrackRow] {
	return func(yield func(store.TrackRow) bool) {
		for _, i := range v.x.trackPositions(sort) {
			if !yield(v.x.rows[i]) {
				return
			}
		}
	}
}

// Len is how many songs there are.
func (v SyncSnapshot) Len() int { return len(v.x.rows) }

// CatalogTracks pages through every song: sort "name" by title, otherwise newest first.
// size is clamped by TrackPageSize.
func (l *Library) CatalogTracks(page, size int, sort string) CatalogPage[store.TrackRow] {
	size = TrackPageSize(size)
	x := l.index()
	positions := x.trackPositions(sort)
	total := len(positions)
	pages := max(1, (total+size-1)/size)
	page = min(max(1, page), pages)
	start := (page - 1) * size
	items := make([]store.TrackRow, 0, min(size, max(0, total-start)))
	for _, i := range positions[start:min(start+size, total)] {
		items = append(items, x.rows[i])
	}
	return CatalogPage[store.TrackRow]{Items: items, Page: page, Pages: pages, Total: total}
}
