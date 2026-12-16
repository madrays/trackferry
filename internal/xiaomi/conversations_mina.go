package xiaomi

// Xiao AI speakers such as M01 (小米小爱音箱 HD) don't expose the
// /device_profile/v2/conversation history used by newer models. Their latest
// native NLP result is available through the Mina ubus relay instead, the same
// endpoint xiaomusic uses for GET_ASK_BY_MINA (mibrain/nlp_result_get).

import (
	"context"
	"encoding/json"
	"errors"
	"sort"
	"strings"
)

// usesMinaConversations reports whether a model's conversation records have
// to be read through the Mina ubus relay rather than the userprofile endpoint.
func usesMinaConversations(hardware string) bool {
	return strings.EqualFold(strings.TrimSpace(hardware), "M01")
}

type minaNLPAnswer struct {
	Domain  string `json:"domain"`
	Action  string `json:"action"`
	Content struct {
		ToSpeak string `json:"to_speak"`
	} `json:"content"`
	Intention struct {
		Query string `json:"query"`
	} `json:"intention"`
}

type minaNLP struct {
	Meta struct {
		RequestID string          `json:"request_id"`
		Timestamp json.RawMessage `json:"timestamp"`
	} `json:"meta"`
	Response struct {
		Answer []minaNLPAnswer `json:"answer"`
	} `json:"response"`
}

func (c *Client) conversationsMina(ctx context.Context, s Session, deviceID string, limit int) ([]Record, error) {
	data, err := c.ubus(ctx, s, deviceID, "mibrain", "nlp_result_get", map[string]any{})
	if err != nil {
		// The device returns a non-zero inner code when it has no NLP result.
		// That is an empty answer, not a reason to hold the conversation
		// watermark back forever.
		var de *DeviceError
		if errors.As(err, &de) {
			return []Record{}, nil
		}
		return nil, err
	}
	var reply struct {
		Code int    `json:"code"`
		Info string `json:"info"`
	}
	if err := json.Unmarshal(data, &reply); err != nil {
		return nil, errf(KindProtocol, "nlp_result_get: unreadable reply")
	}
	if reply.Code != 0 || reply.Info == "" {
		return []Record{}, nil
	}
	var info struct {
		Result []struct {
			NLP json.RawMessage `json:"nlp"`
		} `json:"result"`
	}
	if err := json.Unmarshal([]byte(reply.Info), &info); err != nil {
		return nil, errf(KindProtocol, "nlp_result_get: unreadable info")
	}
	out := make([]Record, 0, len(info.Result))
	for _, item := range info.Result {
		if len(item.NLP) == 0 || string(item.NLP) == "null" {
			continue
		}
		raw := strings.TrimSpace(string(item.NLP))
		var encoded string
		if err := json.Unmarshal(item.NLP, &encoded); err == nil {
			raw = encoded
		}
		var nlp minaNLP
		if err := json.Unmarshal([]byte(raw), &nlp); err != nil {
			return nil, errf(KindProtocol, "nlp_result_get: unreadable nlp")
		}
		rec := Record{RequestID: strings.TrimSpace(nlp.Meta.RequestID), Time: parseInt64JSON(nlp.Meta.Timestamp)}
		for _, a := range nlp.Response.Answer {
			if rec.Query == "" {
				rec.Query = strings.TrimSpace(a.Intention.Query)
			}
			if rec.Answer == "" {
				rec.Answer = strings.TrimSpace(a.Content.ToSpeak)
			}
			if strings.EqualFold(a.Domain, "music") || strings.EqualFold(a.Domain, "player") {
				rec.AnswerTypes = appendOnce(rec.AnswerTypes, "AUDIO")
			}
		}
		if rec.Answer != "" {
			rec.AnswerTypes = appendOnce(rec.AnswerTypes, "TTS")
		}
		if rec.Time == 0 || rec.Query == "" {
			continue
		}
		out = append(out, rec)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Time > out[j].Time })
	if limit > 0 && len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func parseInt64JSON(raw json.RawMessage) int64 {
	s := strings.TrimSpace(string(raw))
	if len(s) >= 2 && s[0] == '"' && s[len(s)-1] == '"' {
		var v string
		if json.Unmarshal(raw, &v) == nil {
			s = v
		}
	}
	var n json.Number
	if err := json.Unmarshal([]byte(s), &n); err != nil {
		return 0
	}
	v, _ := n.Int64()
	return v
}

func appendOnce(values []string, value string) []string {
	for _, v := range values {
		if v == value {
			return values
		}
	}
	return append(values, value)
}
