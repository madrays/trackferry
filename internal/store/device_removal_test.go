package store

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

type speakerRefs struct {
	alarm Alarm
	pair  StereoPair
}

func openTest(t *testing.T) *Store {
	t.Helper()
	s, err := Open(t.Context(), filepath.Join(t.TempDir(), "t.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func syncOf(t *testing.T, s *Store, at time.Time, found ...DiscoveredDevice) SyncResult {
	t.Helper()
	res, err := s.SyncDevices(t.Context(), found, at)
	must(t, err)
	return res
}

// refer gives a speaker everything that can point at one.
func refer(t *testing.T, s *Store, id, peer string) (r speakerRefs) {
	t.Helper()
	ctx, now := t.Context(), time.Now()
	_, err := s.SetDeviceMode(ctx, id, ModeTakeover)
	must(t, err)
	must(t, s.SetDeviceHush(ctx, id, "wait"))
	must(t, s.SetDeviceRouteLearned(ctx, id, RouteAway, 2))
	must(t, s.SetDevicePlayAPILearned(ctx, id, PlayAPIURL, 1))
	r.alarm, err = s.CreateAlarm(ctx, Alarm{Name: "早安", Enabled: true, DeviceID: id, RepeatKind: "once", SourceKind: "favorites", SourceRef: "{}"}, now)
	must(t, err)
	r.pair, err = s.SaveStereoPair(ctx, StereoPair{Name: "客厅", LeadDeviceID: id, PeerDeviceID: peer, PlayAPI: "url", Verified: true}, now)
	must(t, err)
	must(t, s.SetAlarmGrants(ctx, 1, []string{id}))
	must(t, s.SetPendingVolume(ctx, id, 30, now))
	must(t, s.SetSetting(ctx, SettingPlayMode+id, "shuffle"))
	must(t, s.SetSetting(ctx, SettingPushConfig, `{"enabled":true,"speakers":["`+id+`"],"max_volume":40,"hosts":[]}`))
	if ok, err := s.AddCommand(ctx, &Command{DeviceID: id, RequestKey: "r1", Query: "播放晴天", UpstreamMS: 1, SeenMS: now.UnixMilli(), IntentKind: "song", Stage: StageObserved}); !ok || err != nil {
		t.Fatal(ok, err)
	}
	must(t, s.StartRun(ctx, &TakeoverRun{DeviceID: id, Kind: "push", Source: "晴天", StartedMS: now.UnixMilli(), Steps: []Step{}}))
	return r
}

func count(t *testing.T, s *Store, q string, args ...any) (n int) {
	t.Helper()
	must(t, s.rd.QueryRowContext(t.Context(), q, args...).Scan(&n))
	return n
}

func seedUser(t *testing.T, s *Store) {
	t.Helper()
	must(t, s.SetAdminCredential(t.Context(), AdminCredential{Hash: []byte("h"), Salt: []byte("s"), Iterations: 1}, true))
}

func TestDeleteDeviceClearsReferencesAndKeepsHistory(t *testing.T) {
	t.Parallel()
	s, ctx, now := openTest(t), t.Context(), time.Now()
	seedUser(t, s)
	old := DiscoveredDevice{DeviceID: "old", Name: "音箱", Alias: "客厅", Hardware: "L05C", MiotDID: "11", Presence: "online"}
	peer := DiscoveredDevice{DeviceID: "peer", Name: "音箱", Hardware: "L05C", MiotDID: "12", Presence: "online"}
	syncOf(t, s, now, old, peer)
	r := refer(t, s, "old", "peer")

	if err := s.DeleteDevice(ctx, "old", now); !errors.Is(err, ErrInAccount) {
		t.Fatalf("in the account: %v", err)
	}
	if err := s.DeleteDevice(ctx, "nobody", now); !errors.Is(err, ErrNotFound) {
		t.Fatalf("unknown: %v", err)
	}
	if _, err := s.StereoPairByID(ctx, r.pair.ID); err != nil {
		t.Fatalf("a refused deletion changed something: %v", err)
	}

	syncOf(t, s, now, peer)
	must(t, s.DeleteDevice(ctx, "old", now))
	for _, q := range []string{
		"SELECT COUNT(*) FROM devices WHERE device_id = ?", "SELECT COUNT(*) FROM alarms WHERE device_id = ?",
		"SELECT COUNT(*) FROM alarm_grants WHERE device_id = ?", "SELECT COUNT(*) FROM pending_volume WHERE device_id = ?",
		"SELECT COUNT(*) FROM stereo_pairs WHERE lead_device_id = ?", "SELECT COUNT(*) FROM settings WHERE key = 'play.mode.' || ?",
	} {
		if n := count(t, s, q, "old"); n != 0 {
			t.Errorf("%s: %d left", q, n)
		}
	}
	// 只允许推到这一台时，删掉后不能变成“所有音箱都能推”。
	if v, _ := s.Setting(ctx, SettingPushConfig); v != `{"enabled":false,"hosts":[],"max_volume":40,"speakers":[]}` {
		t.Errorf("push config %s", v)
	}
	cmds, err := s.Commands(ctx, "", 0, 10)
	if err != nil || len(cmds) != 1 || cmds[0].DeviceName != "客厅" || cmds[0].DeviceID != "old" {
		t.Fatalf("history %+v %v", cmds, err)
	}
	runs, err := s.Runs(ctx, 10)
	if err != nil || len(runs) != 1 || runs[0].DeviceName != "客厅" {
		t.Fatalf("runs %+v %v", runs, err)
	}

	// 以后又回到账号里：是一台新音箱。
	if res := syncOf(t, s, now, old, peer); res.Added != 1 || res.Rejoined != 0 {
		t.Fatalf("back again: %+v", res)
	}
	d, err := s.Device(ctx, "old")
	if err != nil || d.Mode != ModeOff || d.Hush != "" || d.RouteLearned != "" {
		t.Fatalf("back again: %+v %v", d, err)
	}
}

func TestSpeakerLeftOutOnceKeepsEverything(t *testing.T) {
	t.Parallel()
	s, ctx, now := openTest(t), t.Context(), time.Now()
	seedUser(t, s)
	a := DiscoveredDevice{DeviceID: "a", Name: "音箱", Hardware: "L05C", MiotDID: "11", Presence: "online"}
	b := DiscoveredDevice{DeviceID: "b", Name: "音箱", Hardware: "L05C", MiotDID: "12", Presence: "online"}
	syncOf(t, s, now, a, b)
	r := refer(t, s, "a", "b")
	if res := syncOf(t, s, now, b); res.Missing != 1 || res.Rejoined != 0 {
		t.Fatalf("%+v", res)
	}
	syncOf(t, s, now, a, b)
	d, err := s.Device(ctx, "a")
	if err != nil || !d.InAccount || d.Mode != ModeTakeover || d.Hush != "wait" {
		t.Fatalf("%+v %v", d, err)
	}
	if got, err := s.Alarm(ctx, r.alarm.ID); err != nil || !got.Enabled || got.DeviceID != "a" {
		t.Fatalf("%+v %v", got, err)
	}
	if _, err := s.StereoPairByID(ctx, r.pair.ID); err != nil {
		t.Fatal(err)
	}
}

func TestSameHardwareLinkedAgainTakesItsSettings(t *testing.T) {
	t.Parallel()
	s, ctx, now := openTest(t), t.Context(), time.Now()
	seedUser(t, s)
	peer := DiscoveredDevice{DeviceID: "peer", Name: "音箱", Hardware: "L05C", MiotDID: "12"}
	syncOf(t, s, now, DiscoveredDevice{DeviceID: "old", Name: "音箱", Hardware: "L05C", MiotDID: "11"}, peer)
	r := refer(t, s, "old", "peer")
	res := syncOf(t, s, now.Add(time.Hour), DiscoveredDevice{DeviceID: "new", Name: "音箱", Hardware: "L05C", MiotDID: "11"}, peer)
	if res.Rejoined != 1 || res.Added != 1 {
		t.Fatalf("%+v", res)
	}
	if _, err := s.Device(ctx, "old"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("old still there: %v", err)
	}
	d, err := s.Device(ctx, "new")
	if err != nil || d.Mode != ModeTakeover || d.Hush != "wait" || d.RouteLearned != RouteAway || d.PlayAPILearned != PlayAPIURL {
		t.Fatalf("%+v %v", d, err)
	}
	if a, err := s.Alarm(ctx, r.alarm.ID); err != nil || a.DeviceID != "new" || !a.Enabled {
		t.Fatalf("%+v %v", a, err)
	}
	if p, err := s.StereoPairByID(ctx, r.pair.ID); err != nil || p.LeadDeviceID != "new" || !p.Verified {
		t.Fatalf("%+v %v", p, err)
	}
	if v, _ := s.Setting(ctx, SettingPlayMode+"new"); v != "shuffle" {
		t.Fatalf("play mode %q", v)
	}
	if v, _ := s.Setting(ctx, SettingPushConfig); v != `{"enabled":true,"hosts":[],"max_volume":40,"speakers":["new"]}` {
		t.Fatalf("push config %s", v)
	}
	if v, ok, _ := s.PendingVolume(ctx, "new"); !ok || v != 30 {
		t.Fatalf("pending volume %d %v", v, ok)
	}
	if n := count(t, s, "SELECT COUNT(*) FROM alarm_grants"); n != 0 {
		t.Fatalf("grants came along: %d", n)
	}
	if cmds, err := s.Commands(ctx, "new", 0, 10); err != nil || len(cmds) != 1 {
		t.Fatalf("%+v %v", cmds, err)
	}

	// 又绑定了一次：编号沿着走到最新的那台。
	syncOf(t, s, now.Add(2*time.Hour), DiscoveredDevice{DeviceID: "newer", Name: "音箱", Hardware: "L05C", MiotDID: "11"}, peer)
	if m, err := s.MovedDevices(ctx); err != nil || m["old"] != "newer" || m["new"] != "newer" {
		t.Fatalf("%v %v", m, err)
	}
}

// 升级前就多出来的旧记录：新的那台已经设置过，以它为准；旧闹钟搬过来但关着，免得响两次。
func TestEarlierDuplicateKeepsTheSettingsInUse(t *testing.T) {
	t.Parallel()
	s, ctx, now := openTest(t), t.Context(), time.Now()
	seedUser(t, s)
	mk := func(id, did string) DiscoveredDevice {
		return DiscoveredDevice{DeviceID: id, Name: "音箱", Hardware: "M03A", MiotDID: did}
	}
	syncOf(t, s, now, mk("old", ""), mk("peer", "12"))
	r := refer(t, s, "old", "peer")
	syncOf(t, s, now, mk("new", "11"), mk("peer", "12"))
	_, err := s.SetDeviceMode(ctx, "new", ModeObserve)
	must(t, err)
	_, err = s.db.ExecContext(ctx, "UPDATE devices SET miot_did = '11' WHERE device_id = 'old'")
	must(t, err)
	if res := syncOf(t, s, now, mk("new", "11"), mk("peer", "12")); res.Rejoined != 1 {
		t.Fatalf("%+v", res)
	}
	if d, err := s.Device(ctx, "new"); err != nil || d.Mode != ModeObserve || d.Hush != "" {
		t.Fatalf("%+v %v", d, err)
	}
	if a, err := s.Alarm(ctx, r.alarm.ID); err != nil || a.DeviceID != "new" || a.Enabled {
		t.Fatalf("%+v %v", a, err)
	}
}

func TestLookalikesAreNeverMerged(t *testing.T) {
	t.Parallel()
	old := DiscoveredDevice{DeviceID: "old", Name: "音箱", Alias: "客厅", Hardware: "L05C", MiotDID: "11"}
	for name, found := range map[string][]DiscoveredDevice{
		"同名同型号":   {{DeviceID: "new", Name: "音箱", Alias: "客厅", Hardware: "L05C", MiotDID: "22"}},
		"没给编号":    {{DeviceID: "new", Name: "音箱", Alias: "客厅", Hardware: "L05C"}},
		"型号不同":    {{DeviceID: "new", Name: "音箱", Alias: "客厅", Hardware: "LX06", MiotDID: "11"}},
		"两台报同一编号": {{DeviceID: "new", Name: "音箱", Hardware: "L05C", MiotDID: "11"}, {DeviceID: "new2", Name: "音箱", Hardware: "L05C", MiotDID: "11"}},
	} {
		t.Run(name, func(t *testing.T) {
			s := openTest(t)
			syncOf(t, s, time.Now(), old)
			if res := syncOf(t, s, time.Now(), found...); res.Rejoined != 0 || res.Missing != 1 {
				t.Fatalf("%+v", res)
			}
			if d, err := s.Device(t.Context(), "old"); err != nil || d.InAccount {
				t.Fatalf("%+v %v", d, err)
			}
		})
	}
	for _, did := range []string{"", "0"} {
		s := openTest(t)
		a, b := old, old
		a.MiotDID, b.MiotDID, b.DeviceID = did, did, "new"
		syncOf(t, s, time.Now(), a)
		if res := syncOf(t, s, time.Now(), b); res.Rejoined != 0 {
			t.Fatalf("did %q: %+v", did, res)
		}
	}
}

// 从第 32 号迁移的库升级：旧音箱、设置和历史都在，删除后历史仍有名字。
func TestUpgradeAddsRemovedDevices(t *testing.T) {
	t.Parallel()
	ctx, path := context.Background(), filepath.Join(t.TempDir(), "old.db")
	raw, err := sql.Open("sqlite", "file:"+path+"?_pragma=foreign_keys(ON)")
	must(t, err)
	raw.SetMaxOpenConns(1)
	_, err = raw.Exec(`CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`)
	must(t, err)
	migs, err := loadMigrations()
	must(t, err)
	for _, m := range migs {
		if m.version <= 32 {
			must(t, (&Store{db: raw}).apply(ctx, m))
		}
	}
	at := ts(time.Now())
	_, err = raw.Exec(`INSERT INTO devices(device_id, name, presence, mode, first_seen_at, last_seen_at, in_account) VALUES ('old', '旧音箱', 'online', 'takeover', ?, ?, 0)`, at, at)
	must(t, err)
	_, err = raw.Exec(`INSERT INTO takeover_runs(device_id, kind, source, started_ms) VALUES ('old', 'test', '提示音', 1)`)
	must(t, err)
	must(t, raw.Close())

	s, err := Open(ctx, path)
	must(t, err)
	defer s.Close()
	if d, err := s.Device(ctx, "old"); err != nil || d.Mode != ModeTakeover || d.InAccount {
		t.Fatalf("%+v %v", d, err)
	}
	must(t, s.DeleteDevice(ctx, "old", time.Now()))
	if runs, err := s.Runs(ctx, 10); err != nil || len(runs) != 1 || runs[0].DeviceName != "旧音箱" {
		t.Fatalf("%+v %v", runs, err)
	}
}
