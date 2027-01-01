// Package diagnosis holds the shareable part of a failure. Producers supply
// measurements and fixed labels only, never upstream messages or user input.
package diagnosis

import "strings"

var Version = "dev" // set at startup, like the build shown in settings

type Report struct {
	Code     string      `json:"code"`
	Reason   string      `json:"reason"`
	Evidence string      `json:"evidence"`
	Advice   string      `json:"advice"`
	Action   string      `json:"action,omitempty"`
	Related  string      `json:"related,omitempty"`
	Button   string      `json:"button,omitempty"`
	Fields   [][2]string `json:"fields"`
	Timeline []string    `json:"timeline,omitempty"`
	Copy     string      `json:"copy"`
	TrackID  int64       `json:"track_id,omitempty"`
	Route    string      `json:"route,omitempty"`
	Check    *Report     `json:"check,omitempty"`
}

func New(code, reason, evidence, advice, action, button string) *Report {
	d := &Report{Code: code, Reason: reason, Evidence: evidence, Advice: advice, Action: action, Button: button, Fields: [][2]string{{"TrackFerry", Version}}}
	return d.Complete()
}

func (d *Report) Complete() *Report {
	lines := []string{d.Code + " · " + d.Reason, d.Evidence, d.Advice}
	for _, p := range d.Fields {
		lines = append(lines, p[0]+" "+p[1])
	}
	d.Copy = strings.Join(append(lines, d.Timeline...), "\n")
	return d
}

func (d *Report) WithCheck(c *Report) *Report {
	if d.Check != nil {
		d.Copy = strings.TrimSuffix(d.Copy, "\n复测 · "+d.Check.Copy)
	}
	d.Check = c
	d.Copy += "\n复测 · " + c.Copy
	return d
}

func Login(evidence string) *Report {
	return New("X01", "这次小米登录凭据不可用，无法继续控制音箱。", evidence, "在「设置 → 小爱音箱 → 小米账号」点「重新登录」，用绑定音箱的小米账号扫码。", "xiaomi", "重新登录小米")
}

func NoConverter() *Report {
	return New("F02", "本机没有 ffmpeg，这次没有可代转的曲库服务器。", "MP3 转换不可用。", "把镜像改为 madrays/trackferry:ffmpeg 并重建容器，再打开「无损转 MP3」。", "", "")
}

func Conversion(evidence string) *Report {
	return New("F04", "这次没能生成可播放的 MP3。", evidence, "先在曲库里下载这首的原文件，验证能否完整播放，再与转换结果对照。", "", "")
}
