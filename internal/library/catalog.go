package library

import (
	"cmp"
	"maps"
	"slices"
	"strings"
	"sync"

	"golang.org/x/text/collate"
	"golang.org/x/text/language"

	"trackferry/internal/names"
	"trackferry/internal/store"
)

const catalogPageSize = 24

type CatalogPage[T any] struct {
	Items []T `json:"items"`
	Page  int `json:"page"`
	Pages int `json:"pages"`
	Total int `json:"total"`
}

type catalog struct {
	artists func(*index) artistCatalog
	albums  func() albumCatalog
}

type artistCatalog struct{ byName, byTracks []Artist }
type albumCatalog struct{ byName, byTracks, byAdded []Album }

func catalogNameOrder() func(string, string) int {
	order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
	return func(left, right string) int {
		if result := order.CompareString(left, right); result != 0 {
			return result
		}
		return strings.Compare(left, right)
	}
}

// 首次打开歌手或专辑时只整理这一类。两边可并发，各自使用独立的排序器。
func catalogFor(albums []Album) catalog {
	listArtists := oncePerIndex(func(x *index) artistCatalog {
		artists, rows, byArtist := x.artists, x.rows, x.byArtist
		credited := make(map[string]Artist, len(byArtist))
		for _, artist := range artists {
			credited[names.Norm(artist.Name)] = artist
		}
		// 同一署名只需第一次的写法和第一张非空封面。
		seen := make(map[string]bool, len(artists))
		for i := range rows {
			track := &rows[i]
			if covered, ok := seen[track.Artist]; ok && (covered || track.Cover == "") {
				continue
			}
			seen[track.Artist] = track.Cover != ""
			for credit := range names.ArtistCredits(track.Artist) {
				key := names.Norm(credit)
				if len(byArtist[key]) == 0 {
					continue
				}
				artist, ok := credited[key]
				if !ok {
					artist = Artist{Name: credit, Tracks: len(byArtist[key])}
				}
				if artist.Cover == "" {
					artist.Cover = track.Cover
				}
				credited[key] = artist
			}
		}

		byName := catalogNameOrder()
		sorted := slices.SortedFunc(maps.Values(credited), func(left, right Artist) int { return byName(left.Name, right.Name) })
		byTracks := slices.Clone(sorted)
		slices.SortStableFunc(byTracks, func(left, right Artist) int { return cmp.Compare(right.Tracks, left.Tracks) })
		return artistCatalog{byName: sorted, byTracks: byTracks}
	})
	listAlbums := sync.OnceValue(func() albumCatalog {
		byName := catalogNameOrder()
		sorted := slices.Clone(albums)
		slices.SortFunc(sorted, func(left, right Album) int {
			if n := byName(left.Name, right.Name); n != 0 {
				return n
			}
			return cmp.Or(byName(left.Artist, right.Artist), cmp.Compare(left.ID, right.ID))
		})
		result := albumCatalog{byName: sorted, byTracks: slices.Clone(sorted), byAdded: slices.Clone(sorted)}
		slices.SortStableFunc(result.byTracks, func(left, right Album) int { return cmp.Compare(right.Tracks, left.Tracks) })
		slices.SortStableFunc(result.byAdded, func(left, right Album) int { return cmp.Compare(right.AddedMS, left.AddedMS) })
		return result
	})
	return catalog{artists: listArtists, albums: listAlbums}
}

func paginateCatalog[T any](items []T, page int) CatalogPage[T] {
	total := len(items)
	pages := max(1, (total+catalogPageSize-1)/catalogPageSize)
	page = min(max(1, page), pages)
	start := (page - 1) * catalogPageSize
	return CatalogPage[T]{
		Items: append([]T{}, items[start:min(start+catalogPageSize, total)]...),
		Page:  page, Pages: pages, Total: total,
	}
}

func (l *Library) CatalogArtists(page int, sort string) CatalogPage[Artist] {
	x := l.index()
	catalog := x.catalog.artists(x)
	if sort == "name" {
		return paginateCatalog(catalog.byName, page)
	}
	return paginateCatalog(catalog.byTracks, page)
}

func (l *Library) CatalogAlbums(page int, sort string) CatalogPage[Album] {
	catalog := l.index().catalog.albums()
	switch sort {
	case "name":
		return paginateCatalog(catalog.byName, page)
	case "tracks":
		return paginateCatalog(catalog.byTracks, page)
	default:
		return paginateCatalog(catalog.byAdded, page)
	}
}

// ByTitle puts an album's songs in the order of their titles, as the catalog orders names
// (#54): for a page that would rather not have the album's own order.
func ByTitle(rows []store.TrackRow) {
	order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
	slices.SortStableFunc(rows, func(left, right store.TrackRow) int {
		return cmp.Or(order.CompareString(left.Title, right.Title), strings.Compare(left.Title, right.Title))
	})
}
