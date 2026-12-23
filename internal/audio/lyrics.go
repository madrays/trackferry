package audio

import (
	"fmt"
	"html"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"
)

// 三段只有最后一段另带小数才是时分秒，否则最后一段是冒号分隔的小数。
const clockPattern = `(\d{1,8})\s*:\s*([0-5]?\d)(?:\s*:\s*([0-5]?\d)\s*[.,]\s*(\d+)|\s*[.,:]\s*(\d+))?`

var (
	lineClock    = regexp.MustCompile(`\[\s*` + clockPattern + `\s*\]`)
	leadingClock = regexp.MustCompile("^" + lineClock.String())
	lineNumber   = regexp.MustCompile(`^[（(]?\s*\p{Nd}+\s*[.．、)）:：-]?$`)
	wordClock    = regexp.MustCompile(`<\s*` + clockPattern + `\s*>`)
	lyricOffset  = regexp.MustCompile(`(?i)\[\s*offset\s*:\s*([+-]?)\s*(\d{1,12})\s*\]`)
	lyricInfo    = regexp.MustCompile(`(?i)\[\s*(?:ti|ar|al|by|au|length|re|ve|tool|language|id|kana|ver)\s*:[^\]]*\]`)
	sectionLabel = regexp.MustCompile(`^\[[^\[\]]*\]$`)
	karaokeLine  = regexp.MustCompile(`^\[(\d{1,12}),\d+\]`)
	karaokeWord  = regexp.MustCompile(`\((\d{1,12}),\d+(,\d+)?\)|<(\d{1,12}),\d+,\d+>`)
)

func millis(s string) int64 {
	n, _ := strconv.ParseInt(s, 10, 64)
	return n
}

func clockMS(m []string) int64 {
	min, sec, fraction := millis(m[1]), millis(m[2]), m[5]
	if m[3] != "" {
		min, sec, fraction = min*60+sec, millis(m[3]), m[4]
	}
	return min*60000 + sec*1000 + millis((fraction + "000")[:3])
}

func lyricTime(ms int64) string {
	ms = max(ms, 0)
	return fmt.Sprintf("%02d:%02d.%03d", ms/60000, ms/1000%60, ms%1000)
}

// NormalizeLyrics 只供播放和预览，保留重复时间、空时间行和原来的行序。
func NormalizeLyrics(text string) string {
	out, _ := normalizeLyrics(text)
	return out
}

// HasTimedLyrics 和播放使用同一套识别规则，只有带文字的时间行才值得优先选用。
func HasTimedLyrics(text string) bool {
	_, timed := normalizeLyrics(text)
	return timed
}

func normalizeLyrics(text string) (string, bool) {
	text = strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n")
	text = strings.TrimLeft(text, "\ufeff")
	if !strings.Contains(text, "[") && !strings.Contains(text, "-->") {
		return text, false
	}
	if strings.Contains(text, "-->") {
		if lrc, ok := subtitleLyrics(text); ok {
			text = lrc
		}
	}
	rows := strings.Split(text, "\n")
	kept := rows[:0]
	var offset int64
	count, karaoke := 0, 0
	for _, raw := range rows {
		row := strings.TrimLeft(raw, "\ufeff")
		if strings.Contains(row, "[") {
			row = lyricOffset.ReplaceAllStringFunc(row, func(tag string) string {
				m := lyricOffset.FindStringSubmatch(tag)
				offset = millis(m[1] + m[2])
				return ""
			})
			row = lyricInfo.ReplaceAllString(row, "")
		}
		trimmed := strings.TrimSpace(row)
		if trimmed == "" && row != raw {
			continue
		}
		if karaokeLine.MatchString(trimmed) {
			karaoke++
			count++
		} else if trimmed != "" && !sectionLabel.MatchString(trimmed) {
			count++
		}
		kept = append(kept, row)
	}
	timed, hasTag := false, false
	for i, row := range kept {
		if karaoke*2 > count {
			trimmed := strings.TrimSpace(row)
			if m := karaokeLine.FindStringSubmatch(trimmed); m != nil {
				start := millis(m[1])
				row = "[" + lyricTime(start) + "]" + karaokeWords(trimmed[len(m[0]):], start)
			}
		}
		first := lineClock.FindStringIndex(row)
		if first == nil {
			continue
		}
		prefix := row[:first[0]]
		label := strings.TrimSpace(prefix)
		if utf8.RuneCountInString(label) > 8 || strings.ContainsAny(label, "[]<>") || label != "" && strings.TrimSpace(row[first[1]:]) == "" {
			continue
		}
		hasTag = true
		// 只略过编号。保留分唱标注和正文，与后面的字之间可能有空格。
		if label == "" || lineNumber.MatchString(label) {
			prefix = ""
		}
		// 只有行首相连的时间才是重复唱，其余方括号时间属于这句里的字。
		var b strings.Builder
		var firstTime string
		row = row[first[0]:]
		for {
			next := strings.TrimLeft(row, " \t")
			m := leadingClock.FindStringSubmatch(next)
			if m == nil {
				break
			}
			stamp := lyricTime(clockMS(m) - offset)
			if b.Len() == 0 {
				firstTime = stamp
			}
			b.WriteString("[" + stamp + "]")
			row = next[len(m[0]):]
		}
		row = prefix + row
		if inline := lineClock.FindStringIndex(row); inline != nil {
			// 方括号逐字的第一个字共用行时间。显式写给只拼接逐字段的旧播放器。
			if !wordClock.MatchString(row[:inline[0]]) {
				b.WriteString("<" + firstTime + ">")
			}
			row = lineClock.ReplaceAllStringFunc(row, func(tag string) string { return "<" + tag[1:len(tag)-1] + ">" })
		}
		timed = timed || strings.TrimSpace(wordClock.ReplaceAllString(row, "")) != ""
		b.WriteString(shiftWords(row, offset))
		kept[i] = b.String()
	}
	if !hasTag {
		plain := kept[:0]
		for _, row := range kept {
			if !sectionLabel.MatchString(strings.TrimSpace(row)) {
				plain = append(plain, row)
			}
		}
		kept = plain
	}
	return strings.Join(kept, "\n"), timed
}

func shiftWords(s string, offset int64) string {
	return wordClock.ReplaceAllStringFunc(s, func(tag string) string {
		return "<" + lyricTime(clockMS(wordClock.FindStringSubmatch(tag))-offset) + ">"
	})
}

// QRC 把绝对时间放在字后，YRC 放在字前，KRC 则从行首开始计时。
func karaokeWords(s string, start int64) string {
	var b strings.Builder
	pos := 0
	for _, m := range karaokeWord.FindAllStringSubmatchIndex(s, -1) {
		words := s[pos:m[0]]
		if m[6] >= 0 {
			b.WriteString(words + "<" + lyricTime(start+millis(s[m[6]:m[7]])) + ">")
		} else {
			tag := "<" + lyricTime(millis(s[m[2]:m[3]])) + ">"
			if m[4] >= 0 {
				b.WriteString(words + tag)
			} else {
				b.WriteString(tag + words)
			}
		}
		pos = m[1]
	}
	b.WriteString(s[pos:])
	return b.String()
}

const subtitleTime = `(?:\d{2,6}:)?[0-5]\d:[0-5]\d[.,]\d{3}`

var (
	cueTimes  = regexp.MustCompile(`^(` + subtitleTime + `)\s+-->\s+(` + subtitleTime + `)(?:\s+.*)?$`)
	cueBreak  = regexp.MustCompile(`\n[ \t]*\n+`)
	cueMarkup = regexp.MustCompile(`(?i)</?(?:b|i|u|s|font|c|v|ruby|rt|lang)(?:[.\s][^<>]*)?>|<` + subtitleTime + `>`)
)

// 只在整份字幕能按块读取时转换，避免误吞歌词中的序号和箭头。
func subtitleLyrics(text string) (string, bool) {
	var out []string
	var lastEnd int64
	blocks := cueBreak.Split(strings.TrimSpace(text), -1)
	vtt := strings.HasPrefix(blocks[0], "WEBVTT")
	for i, block := range blocks {
		if vtt {
			if i == 0 {
				if !strings.Contains(block, "-->") {
					continue
				}
				_, block, _ = strings.Cut(block, "\n")
			}
			if strings.HasPrefix(block, "NOTE ") || strings.HasPrefix(block, "NOTE\n") || strings.HasPrefix(block, "STYLE\n") || strings.HasPrefix(block, "REGION\n") {
				continue
			}
		}
		line, words, _ := strings.Cut(block, "\n")
		if !strings.Contains(line, "-->") {
			if _, err := strconv.Atoi(strings.TrimSpace(line)); !vtt && err != nil {
				return "", false
			}
			line, words, _ = strings.Cut(words, "\n")
		}
		m := cueTimes.FindStringSubmatch(strings.TrimSpace(line))
		if m == nil || words == "" || strings.Contains(words, "-->") {
			return "", false
		}
		start := clockMS(lineClock.FindStringSubmatch("[" + m[1] + "]"))
		end := clockMS(lineClock.FindStringSubmatch("[" + m[2] + "]"))
		if end < start {
			return "", false
		}
		// 网页和电视把至少 4 秒的空档显示为间奏。
		if len(out) > 0 && start-lastEnd >= 4000 {
			out = append(out, "["+lyricTime(lastEnd)+"]")
		}
		for row := range strings.SplitSeq(words, "\n") {
			out = append(out, "["+lyricTime(start)+"]"+html.UnescapeString(cueMarkup.ReplaceAllString(row, "")))
		}
		lastEnd = end
	}
	return strings.Join(out, "\n"), len(out) > 0
}
