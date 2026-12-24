package stream

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"
)

// 来源声明的长度偶尔比实际音频长（多见于转码估算）。播放器按声明的长度一直等，歌就停在
// 最后几秒。只有同时满足下面几条才算播完，真正的断网不会走到这里：
//   - 少的部分在整首的最后 5%，且不超过 tailBytes；
//   - 断开后当场续传，来源有应答，但给不出后面的数据；
//   - 播放器再从同一字节来要，来源仍然没有更多数据。
//
// 512 KiB 在 320k 下约 13 秒，够盖住估算误差。再往前断的，一律按断线处理。
const tailBytes = 512 << 10

// againAfter 是第二次停在同一字节后再等多久。第一次已等满 stallAfter，前面的数据这次又都顺利
// 到了，不必再等那么久；手机端 15 秒收不到应答就会放弃。测试会缩短它。
var againAfter = 5 * time.Second

// tails 记住各首歌上一次在结尾附近断开的位置，等播放器从那里再要一次时核对。
type tails struct {
	mu sync.Mutex
	at map[string]tail
}

type tail struct{ off, total int64 }

func (t *tails) remember(key string, off, total int64) {
	if left := total - off; left <= 0 || left > total/20 || left > tailBytes {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.at == nil || len(t.at) >= 64 { // 只为紧接着的重试而记，丢了也只是多试一次
		t.at = map[string]tail{}
	}
	t.at[key] = tail{off, total}
}

// asked 返回记下的断点，前提是播放器正从那个字节继续要。
func (t *tails) asked(key, rng string) (tail, bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	x, ok := t.at[key]
	return x, ok && rng == fmt.Sprintf("bytes=%d-", x.off)
}

// noMore 报告来源是否答了“后面没有数据”，又没说明实际总长。说明了总长的照原样转给播放器。
func noMore(resp *http.Response) bool {
	return resp.Header.Get("Content-Range") == "" && (resp.StatusCode == http.StatusRequestedRangeNotSatisfiable ||
		resp.StatusCode < 300 && resp.ContentLength == 0)
}

// more 报告来源在 last.off 之后还有没有数据。不理会 Range、从头重发的来源，在这里读过前面的部分，
// 再把 resp 改成从断点开始的 206：浏览器不接受用整首来答一段。
func more(resp *http.Response, cancel context.CancelFunc, last tail) bool {
	if noMore(resp) {
		return false
	}
	if resp.StatusCode != http.StatusOK || resp.ContentLength != last.total {
		return true
	}
	t := time.AfterFunc(stallAfter, cancel)
	defer t.Stop()
	buf := make([]byte, 32<<10)
	for left := last.off; left > 0; {
		n, err := resp.Body.Read(buf[:min(int64(len(buf)), left)])
		left -= int64(n)
		if err != nil && left > 0 { // 断在了更前面：说明不了什么，照原来的断线处理
			resp.StatusCode = http.StatusBadGateway
			resp.Header = http.Header{}
			return true
		}
		t.Reset(stallAfter)
	}
	t.Reset(againAfter)
	n, _ := io.ReadAtLeast(resp.Body, buf, 1)
	if n == 0 {
		return false
	}
	resp.StatusCode = http.StatusPartialContent
	resp.Header.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", last.off, last.total-1, last.total))
	resp.Header.Set("Content-Length", fmt.Sprint(last.total-last.off))
	resp.Body = struct {
		io.Reader
		io.Closer
	}{io.MultiReader(bytes.NewReader(buf[:n]), resp.Body), resp.Body}
	return true
}
