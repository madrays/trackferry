package takeover

import (
	"cmp"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"path"
	"regexp"
	"slices"
	"strings"
	"time"

	"trackferry/internal/diagnosis"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

// URLProfile 是对音频推送地址的脱敏特征摘要：不保留真实 IP、域名或令牌，仅保留排障所需信号。
type URLProfile struct {
	Scheme   string `json:"scheme,omitempty"`
	HostKind string `json:"host_kind,omitempty"` // loopback | docker_bridge | private_ipv4 | ipv6 | public_ipv4 | domain | unknown
	Port     string `json:"port,omitempty"`
	Ext      string `json:"ext,omitempty"`
}

// InspectStreamURL 提取音频 URL 的脱敏结构特征（协议、主机类别、端口、扩展名）。
func InspectStreamURL(raw string) URLProfile {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") {
		return URLProfile{HostKind: "unknown"}
	}
	p := URLProfile{
		Scheme: strings.ToLower(u.Scheme),
		Port:   u.Port(),
		Ext:    safeExt(path.Ext(u.Path)),
	}
	if p.Port == "" {
		if p.Scheme == "https" {
			p.Port = "443"
		} else if p.Scheme == "http" {
			p.Port = "80"
		}
	}
	host := strings.ToLower(strings.TrimSpace(u.Hostname()))
	switch {
	case host == "":
		p.HostKind = "unknown"
	case host == "localhost":
		p.HostKind = "loopback"
	default:
		if ip := net.ParseIP(host); ip != nil {
			switch {
			case ip.IsLoopback():
				p.HostKind = "loopback"
			case ip.To4() == nil:
				p.HostKind = "ipv6"
			case isDockerBridgeIPv4(ip.To4()):
				p.HostKind = "docker_bridge"
			case ip.IsPrivate() || ip.IsLinkLocalUnicast():
				p.HostKind = "private_ipv4"
			default:
				p.HostKind = "public_ipv4"
			}
		} else {
			p.HostKind = "domain"
		}
	}
	return p
}

func isDockerBridgeIPv4(ip4 net.IP) bool {
	if len(ip4) != 4 {
		return false
	}
	// Docker 默认网桥与常见 compose 网桥：172.17.0.0/16 ~ 172.31.0.0/16。
	return ip4[0] == 172 && ip4[1] >= 17 && ip4[1] <= 31
}

// HostKindLabel 返回中文地址类别描述，供页面与日志直接阅读。
func (p URLProfile) HostKindLabel() string {
	labels := map[string]string{"loopback": "本机回环地址", "docker_bridge": "内网 IPv4（常见容器网段）", "private_ipv4": "局域网 IPv4", "ipv6": "IPv6 地址", "public_ipv4": "公网 IPv4", "domain": "域名"}
	return cmp.Or(labels[p.HostKind], "未知地址")
}

func (p URLProfile) Summary() string {
	label := p.HostKindLabel()
	if p.Scheme != "" {
		label += " · " + strings.ToUpper(p.Scheme) + " " + p.Port
	}
	return label
}

func routeLabel(route string) string {
	return map[string]string{store.RouteHome: "在家", store.RouteAway: "在外"}[route]
}

func retryDetail(playing bool, prevAPI, api, route string, changedURL bool) string {
	reason := xiaomi.PlayAPIMethod(prevAPI) + " 未收到取流"
	if playing {
		reason = "音箱报在播，但没取歌、进度没动"
	}
	var changes []string
	if api != prevAPI {
		changes = append(changes, xiaomi.PlayAPIMethod(api))
	}
	if changedURL {
		changes = append(changes, cmp.Or(routeLabel(route), "备用")+"线路")
	}
	if len(changes) == 0 {
		return reason + "，按原方式重发"
	}
	return reason + "，自动改用 " + strings.Join(changes, " 和 ") + " 重试"
}

func pushStepDetail(api, route string, p URLProfile, err error) string {
	var parts []string
	if rl := routeLabel(route); rl != "" {
		parts = append(parts, rl+"线路")
	}
	parts = append(parts, xiaomi.PlayAPIMethod(api))
	if p.Ext != "" {
		parts = append(parts, p.Ext)
	}
	if err != nil {
		parts = append(parts, describe(err))
	}
	return strings.Join(parts, " · ")
}

func deviceErrorCode(err error) int {
	var de *xiaomi.DeviceError
	if errors.As(err, &de) {
		return de.Code
	}
	return 0
}

func safeExt(ext string) string {
	switch s := strings.ToLower(ext); s {
	case ".flac", ".wav", ".mp3", ".wma", ".aac", ".m4a", ".ogg", ".opus", ".ape", ".alac", ".aiff", ".dts", ".dsf", ".dff", ".wv", ".mpc", ".tta", ".tak":
		return s
	}
	return ""
}

func loginFailed(err error) bool {
	return xiaomi.KindOf(err) == xiaomi.KindAuth || xiaomi.KindOf(err) == xiaomi.KindExpired
}

func reply(err error) string {
	if err == nil {
		return "小米已受理（返回 0）"
	}
	if code := deviceErrorCode(err); code != 0 {
		return fmt.Sprintf("音箱拒绝 %d", code)
	}
	var xe *xiaomi.Error
	if errors.As(err, &xe) && xe.Code != 0 {
		return fmt.Sprintf("小米码 %d", xe.Code)
	}
	switch xiaomi.KindOf(err) {
	case xiaomi.KindAuth, xiaomi.KindExpired:
		return "登录不可用"
	case xiaomi.KindProtocol:
		return "回包无法解析"
	}
	return "未收到有效回执"
}

func knownNumber(n int64) string {
	if n < 0 {
		return "—"
	}
	return fmt.Sprint(n)
}

func reading(p xiaomi.PlayStatus, err error) string {
	if err != nil {
		return "回读失败 · " + reply(err)
	}
	state := map[int]string{0: "停止", 1: "在播", 2: "暂停", 3: "空闲"}[p.Status]
	return fmt.Sprintf("%s · 音量 %s · %s/%s ms", cmp.Or(state, fmt.Sprintf("状态 %d", p.Status)), knownNumber(int64(p.Volume)), knownNumber(p.Position), knownNumber(p.Duration))
}

type PushAttempt struct {
	API, Route string
	Profile    URLProfile
	Err        error
}

type NoFetchInput struct {
	Attempts      []PushAttempt
	PollCount     int
	LastStatusErr error
	Released      bool
}

const addressAdvice = "在「设置 → 小爱音箱 → 音箱取歌地址」选 NAS 的局域网 IPv4 和对外映射端口，点「保存并试一下」。"

// A cloud receipt proves acceptance only. A private subnet or HTTPS alone
// says nothing about reachability from this speaker.
func DiagnoseNoFetch(in NoFetchInput) *diagnosis.Report {
	var methods []string
	loopback := true
	var p URLProfile
	for _, a := range in.Attempts {
		if a.Err != nil {
			continue
		}
		p = a.Profile
		loopback = loopback && p.HostKind == "loopback"
		if m := xiaomi.PlayAPIMethod(a.API); !slices.Contains(methods, m) {
			methods = append(methods, m)
		}
	}
	evidence := fmt.Sprintf("小米已受理 %s，回读 %d 次，取歌 0 次。", strings.Join(methods, "→"), in.PollCount)
	switch {
	case in.Released:
		return diagnosis.New("S00", "新口令已交给小爱，这次没有继续等待取歌。", evidence, "要测完这次取歌，测试时先不向小爱发新口令。", "tone", "用提示音再测")
	case loopback && len(methods) > 0:
		return diagnosis.New("A01", "音箱连不到 TrackFerry，取歌地址填成了音箱自己（127.0.0.1 这类）。", p.Summary()+"。"+evidence, addressAdvice, "address", "去改取歌地址")
	case loginFailed(in.LastStatusErr):
		return diagnosis.Login(evidence + "末次回读没有可用的小米登录。")
	default:
		return diagnosis.New("A02", "小米收到了播放指令，音箱却没来取歌。", p.Summary()+"。"+evidence, "已排除下发被拒。还差这条线路的 /stream/ 自检，先看服务器能否取到自己的验证文件。", "probe", "自检当前取歌地址")
	}
}

type observation struct {
	NoFetchInput
	firmware  string
	mp3       bool
	volume    int
	firstRead int64
	events    []store.Step
}

func (o *observation) add(at int64, text string) {
	o.events = append(o.events, store.Step{AtMS: at, Detail: text})
}

func dataSize(bytes int64) string {
	switch {
	case bytes >= 1_000_000:
		return fmt.Sprintf("%.1f MB", float64(bytes)/1e6)
	case bytes >= 1000:
		return fmt.Sprintf("%.1f kB", float64(bytes)/1e3)
	default:
		return fmt.Sprintf("%d B", bytes)
	}
}

func (o *observation) poll(at int64, text string) {
	o.events = append(o.events, store.Step{Step: "poll", AtMS: at, Detail: text})
}

var modelPattern = regexp.MustCompile(`^[A-Z][A-Z0-9_-]{1,11}$`)
var firmwarePattern = regexp.MustCompile(`^[0-9]{1,3}(\.[0-9]{1,6}){1,4}([_-][0-9]{1,8})?$`)

func (o *observation) report(r *runner, alt *Track, lastURL string) *diagnosis.Report {
	run, t := r.run, r.req.Track
	selected, route := playingTrack(t, alt, lastURL, r.route)
	var requests []stream.Transfer
	for _, track := range []*Track{&t, alt} {
		if track != nil && track.handle != nil {
			requests = append(requests, track.handle.EndGuard()...)
		}
	}
	if run.Outcome == store.OutcomeConfirmed && r.req.Checked == nil {
		return nil
	}
	hw := strings.ToUpper(r.req.Hardware)
	if !modelPattern.MatchString(hw) {
		hw = "型号未报"
	}
	if !firmwarePattern.MatchString(o.firmware) || net.ParseIP(o.firmware) != nil {
		o.firmware = "未上报"
	}
	profile := InspectStreamURL(t.via(route).URL)
	var last PushAttempt
	if n := len(o.Attempts); n > 0 {
		last = o.Attempts[n-1]
		if run.Outcome != store.OutcomeFetched {
			profile, route = last.Profile, last.Route
		}
	}
	orig := t.Original
	ext := strings.ToUpper(strings.TrimPrefix(safeExt("."+orig.Format), "."))
	sent := strings.ToUpper(strings.TrimPrefix(profile.Ext, "."))
	if selected.MP3 {
		sent = "MP3"
	}
	if sent == "" {
		sent = "未识别"
	}
	if ext == "" {
		ext = "未上报"
	}
	if t.Duration > 0 && run.Kind == "test" {
		ext = sent
		if sent == "WAV" {
			orig.Bits, orig.SampleRate = 16, 22050
		}
	}
	if orig.Bits > 0 {
		ext += fmt.Sprintf(" %dbit", orig.Bits)
	}
	if orig.SampleRate > 0 {
		ext += fmt.Sprintf(" %gkHz", float64(orig.SampleRate)/1000)
	}
	var total int64
	var audio stream.Transfer
	var probes int
	complete := false
	slices.SortStableFunc(requests, func(a, b stream.Transfer) int { return a.Start.Compare(b.Start) })
	for i, q := range requests {
		result := fmt.Sprintf("HTTP %d · %s", q.Code, dataSize(q.Bytes))
		if q.Probe {
			probes++
			result += " 探测"
		} else {
			total += q.Bytes
			complete = q.Total > 0 && q.Total == q.Bytes && !q.End.IsZero() && !q.Interrupted
			switch {
			case q.End.IsZero():
				result += "，仍在传输"
			case q.Interrupted:
				if q.Expected > 0 {
					result += " / " + dataSize(q.Expected)
				}
				result += "，中断"
			case complete:
				result += "，全部取完"
			case q.Code == 206:
				result += "，分段传完"
			case q.Code == 200:
				result += "，传输结束"
			}
			audio = q
		}
		if !q.End.IsZero() {
			result += fmt.Sprintf(" · %dms", q.End.Sub(q.Start).Milliseconds())
		}
		o.add(q.Start.UnixMilli()-run.StartedMS, fmt.Sprintf("取歌 #%d %s", i+1, result))
	}
	if fmtType := map[string]string{"audio/flac": "FLAC", "audio/x-flac": "FLAC", "audio/mpeg": "MP3", "audio/mp4": "M4A", "audio/wav": "WAV", "audio/x-wav": "WAV", "audio/x-ms-wma": "WMA"}[strings.ToLower(audio.MediaType)]; fmtType != "" {
		sent = fmtType
	}
	size := "未上报"
	if orig.Size == 0 && t.Duration > 0 && audio.Total > 0 {
		size = dataSize(audio.Total)
	}
	if orig.Size > 0 {
		size = dataSize(orig.Size)
	}
	stats := fmt.Sprintf("%d 次（探测 %d），正文 %s", len(requests), probes, dataSize(total))
	if complete {
		stats += "，全部取完"
	}
	proof := fmt.Sprintf("取歌 %s，回读 %d 次。", stats, o.PollCount)
	var d *diagnosis.Report
	switch {
	case run.Outcome == store.OutcomeCancelled:
		d = diagnosis.New("S00", run.Detail+"，本次接管已停止。", proof, "等当前操作结束，再点「用提示音再测」。", "tone", "用提示音再测")
	case run.Outcome == store.OutcomeConfirmed:
		d = diagnosis.New("S01", sent+" 复测已读到在播状态。", proof, "请核对本次音箱实际声音，状态回读不能测量声音。", "", "")
		if t.MP3 && sent == "MP3" && total > 0 && !audio.Interrupted {
			d.Reason, d.Advice = "同一首歌转成 MP3 后已确认在播，原来的 FLAC 与这台音箱不兼容。", "这台音箱的「无损转 MP3」已打开。"
		}
	case run.Outcome == store.OutcomeDispatched:
		d = DiagnoseNoFetch(o.NoFetchInput)
	case run.Outcome == store.OutcomeFailed && last.Err != nil:
		if loginFailed(last.Err) {
			d = diagnosis.Login(xiaomi.PlayAPIMethod(last.API) + " 下发时没有可用的小米登录。")
		} else {
			d = diagnosis.New("X02", "这次没能把播放指令发给音箱。", fmt.Sprintf("%s 下发 %d 次，%s。", xiaomi.PlayAPIMethod(last.API), len(o.Attempts), reply(last.Err))+proof, "还差内置提示音的下发回执，换提示音排除曲库文件的影响。", "tone", "换提示音测试")
		}
	case run.Outcome == store.OutcomeFailed:
		d = diagnosis.New("S02", "回读的播放编号与本次下发不同，已停止争抢音箱。", proof, "等另一段播放结束，点「用提示音再测」。", "tone", "用提示音再测")
	case audio.Code >= 400:
		d = diagnosis.New("T03", fmt.Sprintf("取歌请求已到达，服务端返回 HTTP %d。", audio.Code), proof, "已排除取歌地址完全不通。用内置提示音对比同一音箱能否取得服务端文件。", "tone", "换提示音测试")
	case audio.Interrupted:
		d = diagnosis.New("T02", "最后一次取歌只传了 "+dataSize(audio.Bytes)+" 就断开了。", proof, "已排除音箱没有来取歌。还差内置提示音能否传完的对照，点下面测试。", "tone", "换提示音测试")
	case loginFailed(o.LastStatusErr):
		d = diagnosis.Login(proof + "末次回读没有可用的小米登录。")
	case total > 0 && sent == "FLAC" && xiaomi.NoFLAC(hw):
		spec := "FLAC"
		if orig.Bits > 0 && orig.SampleRate > 0 {
			spec = fmt.Sprintf("%dbit/%gkHz 的 FLAC", orig.Bits, float64(orig.SampleRate)/1000)
		}
		reason := "这台音箱很可能放不了这首 " + spec + "。"
		proof = hw + " 有播放 FLAC 时无声的反馈。" + proof
		if complete {
			reason += "歌已全部取走，但没读到在播状态。"
			proof += "已排除下发被拒和文件没传完。"
		} else {
			proof += "已排除下发被拒和地址完全不通。"
		}
		switch {
		case !t.ffmpeg && !t.delegate:
			d = diagnosis.NoConverter()
			d.Reason, d.Evidence = reason+d.Reason, proof
		case o.mp3:
			d = diagnosis.New("F03", reason+"转换已开，但没拿到 MP3。", proof, "已排除开关关闭。换提示音验证这台音箱能否播放兼容格式。", "tone", "换提示音测试")
		default:
			d = diagnosis.New("F01", reason+"「无损转 MP3」现在是关的。", proof, "为这台音箱打开转换，再用这首歌的 MP3 验证。", "mp3", "打开转换并重试")
			if orig.ID == 0 {
				d.Advice, d.Action, d.Button = "在这台音箱设置中打开「无损转 MP3」，再点原曲。", "speakers", "去音箱设置"
			}
		}
	case total > 0 && t.Duration > 0 && run.Kind == "test":
		d = diagnosis.New("S03", fmt.Sprintf("提示音长 %g 秒，音箱取了音频，没读到在播状态。", t.Duration.Seconds()), proof, "听见提示音就算通过。", "", "")
		if o.firstRead > 0 && o.firstRead-audio.Start.UnixMilli() >= t.Duration.Milliseconds() {
			d.Reason = fmt.Sprintf("提示音长 %g 秒，取歌后 %g 秒才读回状态，回读间隔超过了整段时长。", t.Duration.Seconds(), float64(o.firstRead-audio.Start.UnixMilli())/1000)
		}
	default:
		d = diagnosis.New("T01", "音箱来取了这首 "+sent+"，但没读到在播状态。", proof, "已排除下发被拒和地址完全不通。还差内置提示音的回读结果，点下面对照。", "tone", "换提示音测试")
	}
	d.Related = map[string]string{"A01": "取歌地址", "A02": "取歌地址", "F01": "无损转 MP3", "F03": "无损转 MP3", "F02": "ffmpeg", "X02": "播放接口"}[d.Code]
	d.TrackID, d.Route = orig.ID, route
	image := "非镜像或未标记"
	if os.Getenv("TRACKFERRY_IMAGE") == "ffmpeg" {
		image = "转码镜像"
	} else if os.Getenv("TRACKFERRY_DOCKER") == "1" {
		image = "标准镜像"
	}
	vol := knownNumber(int64(o.volume))
	on := map[bool]string{true: "开", false: "关"}
	has := map[bool]string{true: "有", false: "无"}
	hush := map[string]string{HushNormal: "普通", HushStrong: "加强", HushWait: "等小爱说完"}[r.e.style(run.DeviceID)]
	method, code := "未下发", "无"
	if len(o.Attempts) > 0 {
		method, code = xiaomi.PlayAPIMethod(last.API), reply(last.Err)
	}
	d.Fields = append(d.Fields, [][2]string{
		{"部署", image}, {"音箱", hw}, {"固件", o.firmware},
		{"ffmpeg", has[t.ffmpeg]}, {"曲库代转", has[t.delegate]}, {"原格式", ext}, {"原大小", size},
		{"推送", sent}, {"无损转 MP3", on[o.mp3]}, {"取歌地址", routeLabel(route) + profile.Summary()}, {"压住小爱", hush},
		{"播放接口", method}, {"小米回执", code}, {"原音量", vol}, {"开始", time.UnixMilli(run.StartedMS).Format("01-02 15:04:05")},
	}...)
	for _, s := range run.Steps {
		label := map[string]string{StepMute: "静音", StepStop1: "停止小爱", StepStop2: "再次停止", StepWait: "等小爱说完", StepForeign: "检测到其他播放", StepCancelled: "被取代", StepReleased: "交回小爱", StepConfirmed: "确认在播", StepStopped: "停止"}[s.Step]
		if label != "" {
			o.add(s.AtMS, label+map[bool]string{true: " ✓", false: " 失败"}[s.OK])
		}
	}
	o.add(run.FinishedMS-run.StartedMS, "结束确认 · "+d.Code)
	slices.SortStableFunc(o.events, func(a, b store.Step) int { return cmp.Compare(a.AtMS, b.AtMS) })
	// Copy retains every read and the exact byte counts. Only the screen folds repeats.
	clock := func(ms int64) string { return time.UnixMilli(run.StartedMS + ms).Format("15:04:05") }
	var prev int64
	for _, s := range o.events {
		d.Timeline = append(d.Timeline, fmt.Sprintf("%s +%dms %s", clock(s.AtMS), s.AtMS-prev, s.Detail))
		prev = s.AtMS
	}
	d.Complete()
	for i, q := range requests {
		d.Copy += fmt.Sprintf("\n取歌 #%d · %d B", i+1, q.Bytes)
	}
	lines := d.Timeline[:0]
	for i := 0; i < len(o.events); {
		j := i + 1
		for j < len(o.events) && o.events[i].Step == "poll" && o.events[j].Step == "poll" && o.events[j].Detail == o.events[i].Detail {
			j++
		}
		line := d.Timeline[i]
		if j > i+1 {
			start, rest, _ := strings.Cut(line, " ")
			line = fmt.Sprintf("%s–%s %s · 回读 %d 次没变化", start, clock(o.events[j-1].AtMS), rest, j-i)
		}
		lines = append(lines, line)
		i = j
	}
	d.Timeline = lines
	return d
}
