package library

import (
	"slices"

	"trackferry/internal/names"
	"trackferry/internal/store"
)

// Multiple sources share one displayed row, preferring a ready source over a pending cut. The
// others are its twins: they keep their IDs (a queue or a list may point at one, and finds the
// shown copy), and playing falls back to them when the shown one cannot be reached.

// twinGap is how far apart two copies' lengths may be and still be one song: tags and
// encoders round differently, a live take or another edit is longer.
const twinGap = 3000

// sourceOf names where a song comes from: a server's kind, or "files"; "" when no known
// server's (kept before paths named their server).
func (l *Library) sourceOf(t store.TrackRow) string {
	if !t.Remote() {
		return SourceFiles
	}
	if srv := l.ServerOf(t.Path); srv != nil {
		return srv.Kind()
	}
	return ""
}

// twin pairs the rows (in the order of their sources) into songs: it returns those shown and,
// by the ID of each shown, its twins in the order of their sources. Only copies from different
// sources pair: two takes in one library are both meant to be there.
func (l *Library) twin(rows []store.TrackRow, rank map[string]int) ([]store.TrackRow, map[int64][]store.TrackRow) {
	if len(rank) < 2 {
		return rows, nil
	}
	src := make([]string, len(rows))
	for i, t := range rows {
		src[i] = l.sourceOf(t)
	}
	groups := map[string][]int{}
	for i, t := range rows {
		title := names.Norm(t.Title)
		if title == "" || t.Cue != nil && t.Cue.Local != nil && !t.Tagged {
			continue
		}
		k := title + "\x00" + names.Norm(t.Artist)
		groups[k] = append(groups[k], i)
	}
	var twins map[int64][]store.TrackRow
	gone := map[int]bool{}
	for _, g := range groups {
		if len(g) < 2 {
			continue
		}
		// Prefer an independent file over a cut that depends on Feiniu
		// producing the right audio. Ordinary copies keep their source order.
		priority := func(i int) int {
			if c := rows[i].Cue; c != nil && c.Local == nil && c.Version == "" {
				return len(rank)
			}
			return rank[src[i]]
		}
		slices.SortStableFunc(g, func(a, b int) int { return priority(a) - priority(b) })
		type shown struct {
			i    int
			from map[string]bool
		}
		var kept []shown
		for _, i := range g {
			placed := false
			for j := range kept {
				p := rows[kept[j].i]
				if kept[j].from[src[i]] || !sameLength(p.DurationMS, rows[i].DurationMS) {
					continue
				}
				if twins == nil {
					twins = map[int64][]store.TrackRow{}
				}
				twins[p.ID] = append(twins[p.ID], rows[i])
				kept[j].from[src[i]] = true
				gone[i], placed = true, true
				break
			}
			if !placed {
				kept = append(kept, shown{i, map[string]bool{src[i]: true}})
			}
		}
	}
	if len(gone) == 0 {
		return rows, nil
	}
	out := make([]store.TrackRow, 0, len(rows)-len(gone))
	for i, t := range rows {
		if !gone[i] {
			out = append(out, t)
		}
	}
	return out, twins
}

// sameLength: a song of unknown length is the same as none, since a hidden version (a live
// one, say) is lost to the listener, while one shown twice is merely seen twice.
func sameLength(a, b int64) bool {
	if a <= 0 || b <= 0 {
		return false
	}
	d := a - b
	return d <= twinGap && d >= -twinGap
}

// join records the twins: their IDs and paths find the copy shown, and a song is a
// favourite when any copy is.
func (x *index) join(twins map[int64][]store.TrackRow) *index {
	if len(twins) == 0 {
		return x
	}
	x.twins = twins
	for id, ts := range twins {
		i, ok := x.byID[id]
		if !ok {
			continue
		}
		for _, t := range ts {
			x.byID[t.ID], x.byPath[t.Path] = i, i
			if t.Favorite && !x.rows[i].Favorite {
				x.markRow(i, true)
			}
		}
	}
	return x
}

// twinFavorite reports whether a twin of row i is a favourite as saved.
func (x *index) twinFavorite(i int) bool {
	for _, t := range x.twins[x.rows[i].ID] {
		if t.Favorite {
			return true
		}
	}
	return false
}

// OutputCopy changes the audio source only. Queue positions, list references
// and favourite state remain those of the displayed recording.
func (v SyncSnapshot) OutputCopy(t store.TrackRow, check func(store.TrackRow) error) (store.TrackRow, error) {
	if check == nil {
		return t, nil
	}
	err := check(t)
	if err != nil && v.x != nil {
		for _, copy := range v.x.twins[t.ID] {
			if SameRecording(t, copy) && check(copy) == nil {
				copy.ID, copy.Favorite = t.ID, t.Favorite
				return copy, nil
			}
		}
	}
	return t, err
}

func (v SyncSnapshot) PushError(id int64, check func(store.TrackRow) error) error {
	if id > 0 && v.x != nil {
		if t, ok := v.Track(id); ok {
			_, err := v.OutputCopy(t, check)
			return err
		}
	}
	return nil
}

// OutputQueue retains occurrences, including repeats and online items. Only
// -1 means a whole list. A named occurrence must survive or nothing changes.
func OutputQueue[T any](items []T, index int, check func(T) error) ([]T, int, error) {
	at := index
	var why error
	var out []T
	for i, item := range items {
		if err := check(item); err != nil {
			if i == index {
				return nil, 0, err
			}
			if why == nil {
				out = append(make([]T, 0, len(items)-1), items[:i]...)
			}
			why = err
			if i < index {
				at--
			}
		} else if why != nil {
			out = append(out, item)
		}
	}
	if why == nil {
		return items, index, nil
	}
	if len(out) == 0 {
		return nil, 0, why
	}
	return out, at, nil
}

// Copies are the copies of a song to play it from: the one shown first, then its twins in
// the order of their sources. None when the song is not in the library.
func (l *Library) Copies(id int64) []store.TrackRow {
	x := l.index()
	i, ok := x.byID[id]
	if !ok {
		return nil
	}
	t := x.rows[i]
	return append([]store.TrackRow{t}, x.twins[t.ID]...)
}

// Sources ranks: each source on by its place in the order.
func rankOf(order []string) map[string]int {
	r := make(map[string]int, len(order))
	for i, k := range order {
		r[k] = i
	}
	return r
}

// CopiesAt are the copies of the song at a path, that path's own first: a queue that holds a
// copy keeps playing that one while its source answers.
func (l *Library) CopiesAt(path string) []store.TrackRow {
	x := l.index()
	i, ok := x.byPath[path]
	if !ok {
		return nil
	}
	all := append([]store.TrackRow{x.rows[i]}, x.twins[x.rows[i].ID]...)
	for j, t := range all {
		if t.Path == path && j > 0 {
			return append([]store.TrackRow{t}, slices.Delete(slices.Clone(all), j, j+1)...)
		}
	}
	return all
}

// CopyOn is the copy of a song that a server holds.
func (l *Library) CopyOn(id int64, kind string) (store.TrackRow, bool) {
	for _, c := range l.Copies(id) {
		if srv := l.ServerOf(c.Path); c.GUID != "" && srv != nil && srv.Kind() == kind {
			return c, true
		}
	}
	return store.TrackRow{}, false
}
