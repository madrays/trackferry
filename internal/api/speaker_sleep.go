package api

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"

	"trackferry/internal/store"
	"trackferry/internal/takeover"
)

// Zero cancels an existing plan, so missing, null, duplicate and trailing
// values must never be interpreted as zero.
func sleepRequest(body io.Reader) (int, *string, bool) {
	dec := json.NewDecoder(body)
	if t, err := dec.Token(); err != nil || t != json.Delim('{') {
		return 0, nil, false
	}
	var minutes *int
	var expected *string
	for dec.More() {
		k, err := dec.Token()
		if err != nil {
			return 0, nil, false
		}
		switch k {
		case "minutes":
			if minutes != nil || dec.Decode(&minutes) != nil || minutes == nil {
				return 0, nil, false
			}
		case "expected_revision":
			if expected != nil || dec.Decode(&expected) != nil || expected == nil {
				return 0, nil, false
			}
		default:
			return 0, nil, false
		}
	}
	if t, err := dec.Token(); err != nil || t != json.Delim('}') || minutes == nil || dec.Decode(new(any)) != io.EOF {
		return 0, nil, false
	}
	return *minutes, expected, true
}

func (s *Server) speakerSleep(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var plan takeover.SleepTimer
	var err error
	if r.Method == http.MethodPost {
		minutes, expected, ok := sleepRequest(http.MaxBytesReader(w, r.Body, 4096))
		if !ok {
			writeError(w, 400, "bad_json", "请提交分钟数和可选的定时版本")
			return
		}
		if !s.requireHomeControl(w, r) {
			return
		}
		p, _ := principalFromContext(r.Context())
		owner := ""
		if p.Kind == PrincipalUser {
			owner = strconv.FormatInt(p.UserID, 10)
		}
		plan, err = s.Engine.SetSleepTimer(r.Context(), id, minutes, owner, expected)
	} else {
		plan, err = s.Engine.SleepTimer(r.Context(), id)
	}
	switch {
	case errors.Is(err, store.ErrLocalOnly), r.Context().Err() != nil:
		writeLocalOnly(w)
	case errors.Is(err, store.ErrNotFound):
		writeError(w, 404, "no_device", "没有这台音箱")
	case errors.Is(err, store.ErrSleepDevice):
		writeError(w, 409, "device_off", err.Error())
	case errors.Is(err, store.ErrSleepConflict):
		writeError(w, 409, "revision_conflict", err.Error())
	case errors.Is(err, takeover.ErrSleepMinutes):
		writeError(w, 400, "bad_minutes", err.Error())
	case err != nil:
		writeError(w, 503, "unavailable", "睡眠定时暂时不可用")
	default:
		if s.requireHomeControl(w, r) {
			writeJSON(w, http.StatusOK, plan)
		}
	}
}
