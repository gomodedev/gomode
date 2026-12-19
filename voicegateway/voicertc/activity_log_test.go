// Tests that voice gateway activity logs keep each session message except drafts, transport negotiation and playback reports.

package voicertc

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	"github.com/klauspost/compress/zstd"
)

func TestActivityLog(t *testing.T) {
	t.Parallel()
	t.Run("record", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			dir := t.TempDir()
			log, err := openActivityLog(dir, "session-1", voiceapi.ProtocolV3)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := log.close(); err != nil {
					t.Fatal(err)
				}
			})

			for _, event := range []struct {
				source  activitydata.Source
				message string
			}{
				{activitydata.SourceClient, `{"kind":"session.setup","context":{"systemInstruction":"Initial context","text":"Current task"},"extension":{"future":[true,null,42]}}`},
				{activitydata.SourceClient, `{"kind":"rtc.offer","sdp":"never persist this offer"}`},
				{activitydata.SourceGateway, `{"kind":"session.ready"}`},
				{activitydata.SourceGateway, `{"kind":"transcript.delta","speaker":"user","text":"hello"}`},
				{activitydata.SourceGateway, `{"kind":"transcript.draft","id":"a","text":"never persist this draft"}`},
				{activitydata.SourceGateway, `{"kind":"reasoning.delta","text":"weigh both dates"}`},
				{activitydata.SourceGateway, `{"kind":"tool.call","id":"call-1","name":"tasks_list","args":{}}`},
				{activitydata.SourceClient, `{"kind":"tool.result","id":"call-1","name":"tasks_list","result":{"tasks":[]}}`},
				{activitydata.SourceGateway, `{"kind":"interrupted","source":"user","message":"barge-in"}`},
				{activitydata.SourceGateway, `{"kind":"error","message":"llm: upstream refused the request","recoverable":true}`},
				{activitydata.SourceGateway, `{"kind":"speech.ended","speaker":"assistant"}`},
				{activitydata.SourceClient, `{"kind":"peer.playback","planID":"p","totalSamplesReceived":480,"audible":true}`},
				{activitydata.SourceGateway, `{"kind":"peer.output","planID":"p","muted":true}`},
				{activitydata.SourceGateway, `{"kind":"turn.status","state":"idle"}`},
				{activitydata.SourceClient, `{"kind":"context.update","context":{"text":"Handoff"}}`},
			} {
				if err := log.record(event.source, []byte(event.message)); err != nil {
					t.Fatal(err)
				}
			}

			if err := log.close(); err != nil {
				t.Fatal(err)
			}
			paths, err := filepath.Glob(filepath.Join(dir, "????-??-??-??-??-session-1.jsonl.zst"))
			if err != nil {
				t.Fatal(err)
			}
			if len(paths) != 1 {
				t.Fatalf("activity log paths = %v, want one timestamped session log", paths)
			}
			if _, err := os.Stat(strings.TrimSuffix(paths[0], ".zst")); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("raw activity log still present or inaccessible: %v", err)
			}
			data := readActivityArchive(t, paths[0])
			if bytes.Contains(data, []byte("never persist this draft")) {
				t.Fatal("ephemeral draft persisted")
			}
			if bytes.Contains(data, []byte("never persist this offer")) {
				t.Fatal("transport negotiation persisted")
			}
			if !bytes.Contains(data, []byte(`"src":"client"`)) || bytes.Contains(data, []byte(`"dir"`)) {
				t.Fatalf("log fields = %s, want src without dir", data)
			}
			var records []activitydata.Record
			for line := range bytes.SplitSeq(data, []byte{'\n'}) {
				if len(line) == 0 {
					continue
				}
				var fields map[string]jsontext.Value
				if err := json.Unmarshal(line, &fields); err != nil {
					t.Fatal(err)
				}
				if len(fields) != 5 || fields["ts"] == nil || fields["src"] == nil || string(fields["protocol"]) != `"v3"` || fields["kind"] == nil || fields["msg"] == nil {
					t.Fatalf("activity record shape = %s", line)
				}
				var record activitydata.Record
				if err := json.Unmarshal(line, &record); err != nil {
					t.Fatal(err)
				}
				if record.Timestamp.IsZero() {
					t.Fatalf("record %s has no timestamp", line)
				}
				records = append(records, record)
			}
			kinds := make([]string, 0, len(records))
			for _, record := range records {
				kinds = append(kinds, record.Kind)
			}
			wantKinds := []string{
				"session.setup", "session.ready", "transcript.delta", "reasoning.delta", "tool.call", "tool.result",
				"interrupted", "error", "speech.ended", "peer.output", "turn.status", "context.update",
			}
			if !slices.Equal(kinds, wantKinds) {
				t.Fatalf("record kinds = %v, want %v", kinds, wantKinds)
			}
			if records[0].Source != activitydata.SourceClient || !bytes.Contains(records[0].Message, []byte("Initial context")) {
				t.Fatalf("first record = %+v, want initial context", records[0])
			}
			if !bytes.Contains(records[0].Message, []byte(`"extension":{"future":[true,null,42]}`)) {
				t.Fatalf("opaque extension lost: %s", records[0].Message)
			}
			if records[5].Source != activitydata.SourceClient || records[11].Source != activitydata.SourceClient {
				t.Fatalf("client records = %+v and %+v, want client sources", records[5], records[11])
			}
			if !bytes.Contains(records[7].Message, []byte("upstream refused")) {
				t.Fatalf("error record = %+v, want the failure persisted", records[7])
			}
		})

		t.Run("error", func(t *testing.T) {
			t.Parallel()
			dir := t.TempDir()
			log, err := openActivityLog(dir, "test", voiceapi.ProtocolV3)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = log.close() })
			if err := log.record(activitydata.SourceClient, []byte(`{"kind":"user.message","text":"hello"}`)); err != nil {
				t.Fatal(err)
			}
			path := log.f.Name()
			if err := os.WriteFile(path+".zst.tmp", nil, 0o600); err != nil {
				t.Fatal(err)
			}
			if err := log.close(); !errors.Is(err, os.ErrExist) {
				t.Fatalf("close error = %v, want temporary file collision", err)
			}
			data, err := os.ReadFile(path) //nolint:gosec // Test-owned path inside t.TempDir.
			if err != nil {
				t.Fatal(err)
			}
			var record activitydata.Record
			if err := json.Unmarshal(data, &record); err != nil || record.Kind != "user.message" {
				t.Fatalf("original activity record = %s, %v", data, err)
			}
		})
	})
}

func readActivityArchive(t *testing.T, path string) []byte {
	data, err := os.ReadFile(path) //nolint:gosec // Test-owned path inside t.TempDir.
	if err != nil {
		t.Fatal(err)
	}
	dec, err := zstd.NewReader(nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(dec.Close)
	data, err = dec.DecodeAll(data, nil)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func TestPruneActivityLogs(t *testing.T) {
	t.Parallel()
	dir := t.TempDir()
	now := time.Now()
	for _, name := range []string{
		"2026-08-01-11-00-1234567890abcdef.jsonl",
		"2026-08-01-11-00-1234567890abcdee.jsonl.zst",
		"2026-08-01-11-00-1234567890abcded.jsonl.zst.tmp",
		"2026-08-01-11-00-1234567890abcdec.jsonl.zst",
		"unrelated.jsonl.zst",
	} {
		path := filepath.Join(dir, name)
		if err := os.WriteFile(path, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		age := 91 * 24 * time.Hour
		if name == "2026-08-01-11-00-1234567890abcdec.jsonl.zst" {
			age = 89 * 24 * time.Hour
		}
		if err := os.Chtimes(path, now.Add(-age), now.Add(-age)); err != nil {
			t.Fatal(err)
		}
	}
	if err := pruneActivityLogs(dir); err != nil {
		t.Fatal(err)
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 2 || entries[0].Name() != "2026-08-01-11-00-1234567890abcdec.jsonl.zst" || entries[1].Name() != "unrelated.jsonl.zst" {
		t.Fatalf("remaining files = %v", entries)
	}
}
