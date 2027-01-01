package library

import (
	"context"
	"strings"
	"testing"
)

func TestScanDiagnosisSeparatesSources(t *testing.T) {
	fn := &Report{Source: KindFeiniu, Skipped: 2, SkippedBy: map[string]int{"format": 2}, SkippedSome: map[string][]string{"format": {"SECRET"}}, Error: "SECRET"}
	fn.diagnose(context.DeadlineExceeded)
	if fn.Diagnosis.Code != "L01" || strings.Contains(fn.Diagnosis.Copy, "SECRET") {
		t.Fatal(fn.Diagnosis)
	}
	multi := Report{Source: "many", Skipped: 2, Parts: []*Report{fn}}
	multi.diagnose(nil)
	if multi.Diagnosis != nil {
		t.Fatal(multi.Diagnosis)
	}
	multi.skip("SECRET", "SECRET")
	multi.diagnose(nil)
	if multi.Diagnosis.Code != "L02" || strings.Contains(multi.Diagnosis.Copy, "SECRET") {
		t.Fatal(multi.Diagnosis)
	}
}
