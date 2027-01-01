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
	switch p.HostKind {
	case "loopback":
		return "本机回环地址"
	case "docker_bridge":
		return "内网 IPv4（常见容器网段）"
	case "private_ipv4":
		return "局域网 IPv4"
	case "ipv6":
		return "IPv6 地址"
	case "public_ipv4":
		return "公网 IPv4"
	case "domain":
		return "域名"
	default:
		return "未知地址"
	}
}

// Summary 返回不含真实地址和令牌的简短特征串。
func (p URLProfile) Summary() string {
	var parts []string
	if p.Scheme != "" {
		parts = append(parts, strings.ToUpper(p.Scheme))
	}
	parts = append(parts, p.HostKindLabel())
	if p.Port != "" {
		parts = append(parts, "端口 "+p.Port)
	}
	if p.Ext != "" {
		parts = append(parts, "格式 "+p.Ext)
	}
	return strings.Join(parts, " · ")
}

func routeLabel(route string) string {
	switch route {
	case store.RouteHome:
		return "在家"
	case store.RouteAway:
		return "在外"
	default:
		return ""
	}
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
		return "受理 0"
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

func reading(p xiaomi.PlayStatus, err error) string {
	if err != nil {
		return "回读失败 · " + reply(err)
	}
	state := map[int]string{0: "停止", 1: "在播", 2: "暂停", 3: "空闲"}[p.Status]
	return fmt.Sprintf("%s(%d) 音量%d · %d/%dms", state, p.Status, p.Volume, p.Position, p.Duration)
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

const addressAdvice = "在「取歌地址」选 NAS 的局域网 IPv4 和对外映射端口，点「保存并试一下」。"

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
		return diagnosis.New("A01", "取歌地址指向音箱自己，连不到 TrackFerry。", p.Summary()+"。"+evidence, addressAdvice, "address", "去改取歌地址")
	case loginFailed(in.LastStatusErr):
		return diagnosis.Login(evidence + "末次回读没有可用的小米登录。")
	default:
		return diagnosis.New("A02", p.Summary()+"，音箱没来取歌。", evidence, "已排除下发被拒。还差这条线路的 /stream/ 自检，先看服务器能否取到自己的验证文件。", "probe", "自检当前取歌地址")
	}
}

type observation struct {
	NoFetchInput
	firmware string
	mp3      bool
	volume   int
	events   []store.Step
}

func (o *observation) add(at int64, text string) {
	o.events = append(o.events, store.Step{AtMS: at, Detail: text})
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
	slices.SortStableFunc(requests, func(a, b stream.Transfer) int { return a.Start.Compare(b.Start) })
	for i, q := range requests {
		result := fmt.Sprintf("HTTP %d · %d B", q.Code, q.Bytes)
		if q.Probe {
			probes++
			result += " 探测"
		} else {
			total += q.Bytes
			if q.Expected > 0 {
				result = fmt.Sprintf("HTTP %d · %d/%d B", q.Code, q.Bytes, q.Expected)
			}
			switch {
			case q.End.IsZero():
				result += " 传输中"
			case q.Interrupted:
				result += " 中断"
			case q.Code == 200 || q.Code == 206:
				result += " 完成"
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
		size = fmt.Sprintf("%d B", audio.Total)
	}
	if orig.Size > 0 {
		size = fmt.Sprintf("%d B", orig.Size)
	}
	stats := fmt.Sprintf("%d 次（探测 %d）· 正文 %d B", len(requests), probes, total)
	proof := fmt.Sprintf("取歌 %s，回读 %d 次。", stats, o.PollCount)
	var d *diagnosis.Report
	switch {
	case run.Outcome == store.OutcomeCancelled:
		d = diagnosis.New("S00", run.Detail+"，本次接管已停止。", proof, "等当前操作结束，再点「用提示音再测」。", "tone", "用提示音再测")
	case run.Outcome == store.OutcomeConfirmed:
		d = diagnosis.New("S01", sent+" 复测已读到在播状态。", proof, "请核对本次音箱实际声音，状态回读不能测量声音。", "", "")
	case run.Outcome == store.OutcomeDispatched:
		d = DiagnoseNoFetch(o.NoFetchInput)
	case run.Outcome == store.OutcomeFailed && last.Err != nil:
		if loginFailed(last.Err) {
			d = diagnosis.Login(xiaomi.PlayAPIMethod(last.API) + " 下发时没有可用的小米登录。")
		} else {
			d = diagnosis.New("X02", xiaomi.PlayAPIMethod(last.API)+" 下发失败，"+reply(last.Err)+"。", fmt.Sprintf("下发 %d 次。", len(o.Attempts))+proof, "还差内置提示音的下发回执，换提示音排除曲库文件的影响。", "tone", "换提示音测试")
		}
	case run.Outcome == store.OutcomeFailed:
		d = diagnosis.New("S02", "回读的播放编号与本次下发不同，已停止争抢音箱。", proof, "等另一段播放结束，点「用提示音再测」。", "tone", "用提示音再测")
	case audio.Code >= 400:
		d = diagnosis.New("T03", fmt.Sprintf("取歌请求已到达，服务端返回 HTTP %d。", audio.Code), proof, "已排除取歌地址完全不通。用内置提示音对比同一音箱能否取得服务端文件。", "tone", "换提示音测试")
	case audio.Interrupted:
		d = diagnosis.New("T02", fmt.Sprintf("最后一次取歌传了 %d B 就中断了。", audio.Bytes), proof, "已排除音箱没有来取歌。还差内置提示音能否传完的对照，点下面测试。", "tone", "换提示音测试")
	case loginFailed(o.LastStatusErr):
		d = diagnosis.Login(proof + "末次回读没有可用的小米登录。")
	case total > 0 && sent == "FLAC" && xiaomi.NoFLAC(hw):
		reason := fmt.Sprintf("%s 放不了 FLAC，这次已发出 %d B FLAC。", hw, total)
		switch {
		case !t.ffmpeg && !t.delegate:
			d = diagnosis.New("F02", reason+"本机没有 ffmpeg，这首也不能让曲库服务器代转。", proof, "把镜像改为 madrays/trackferry:ffmpeg 并重建容器，再打开「无损转 MP3」。", "", "")
		case o.mp3:
			d = diagnosis.New("F03", reason+"转换已开，但没拿到 MP3。", proof, "已排除开关关闭。换提示音验证这台音箱能否播放兼容格式。", "tone", "换提示音测试")
		default:
			d = diagnosis.New("F01", reason+"「无损转 MP3」关着。", proof, "为这台音箱打开转换，再用这首歌的 MP3 验证。", "mp3", "打开转换并重试")
			if orig.ID == 0 {
				d.Advice, d.Action, d.Button = "在这台音箱设置中打开「无损转 MP3」，再点原曲。", "speakers", "去音箱设置"
			}
		}
	case total > 0 && t.Duration > 0 && run.Kind == "test":
		d = diagnosis.New("S03", fmt.Sprintf("提示音长 %g 秒，音箱取了音频，没读到在播状态。", t.Duration.Seconds()), proof, "听见提示音就算通过。短音频若在两次回读之间放完，服务端无法确认。", "", "")
	default:
		d = diagnosis.New("T01", sent+" 已收到取歌请求，没有确认在播。", proof, "已排除下发被拒和地址完全不通。还差内置提示音的回读结果，点下面对照。", "tone", "换提示音测试")
	}
	switch d.Code {
	case "A01", "A02":
		d.Related = "取歌地址"
	case "F01", "F03":
		d.Related = "无损转 MP3"
	case "F02":
		d.Related = "ffmpeg"
	case "X02":
		d.Related = "播放接口"
	}
	d.TrackID, d.Route = orig.ID, route
	image := "非镜像或未标记"
	if os.Getenv("TRACKFERRY_IMAGE") == "ffmpeg" {
		image = "转码镜像"
	} else if os.Getenv("TRACKFERRY_DOCKER") == "1" {
		image = "标准镜像"
	}
	vol := "未上报"
	if o.volume >= 0 {
		vol = fmt.Sprint(o.volume)
	}
	on := map[bool]string{true: "开", false: "关"}
	has := map[bool]string{true: "有", false: "无"}
	hush := map[string]string{HushNormal: "普通", HushStrong: "加强", HushWait: "等小爱说完"}[r.e.style(run.DeviceID)]
	method, code := "未下发", "无"
	if len(o.Attempts) > 0 {
		method, code = xiaomi.PlayAPIMethod(last.API), reply(last.Err)
	}
	profile.Ext = ""
	d.Fields = append(d.Fields, [][2]string{{"部署", image}, {"音箱", hw}, {"固件", o.firmware}, {"ffmpeg", has[t.ffmpeg]}, {"曲库代转", has[t.delegate]}, {"原格式", ext}, {"原大小", size}, {"推送", sent}, {"无损转 MP3", on[o.mp3]}, {"取歌地址", routeLabel(route) + profile.Summary()}, {"压住小爱", hush}, {"播放接口", method}, {"小米回执", code}, {"原音量", vol}, {"开始", time.UnixMilli(run.StartedMS).Format("01-02 15:04:05")}}...)
	for _, s := range run.Steps {
		label := map[string]string{StepMute: "静音", StepStop1: "停止小爱", StepStop2: "再次停止", StepWait: "等小爱说完", StepForeign: "检测到其他播放", StepCancelled: "被取代", StepReleased: "交回小爱", StepConfirmed: "确认在播", StepStopped: "停止"}[s.Step]
		if label != "" {
			o.add(s.AtMS, label+map[bool]string{true: " ✓", false: " 失败"}[s.OK])
		}
	}
	o.add(run.FinishedMS-run.StartedMS, "结束确认 · "+d.Code)
	slices.SortStableFunc(o.events, func(a, b store.Step) int { return cmp.Compare(a.AtMS, b.AtMS) })
	var prev int64
	for _, s := range o.events {
		d.Timeline = append(d.Timeline, fmt.Sprintf("%s +%dms %s", time.UnixMilli(run.StartedMS+s.AtMS).Format("15:04:05"), s.AtMS-prev, s.Detail))
		prev = s.AtMS
	}
	return d.Complete()
}
