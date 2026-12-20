// Voice gateway activity log persistence: each session's protocol messages, in the order the gateway saw them.

package voicertc

import (
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"time"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/klauspost/compress/zstd"
	"github.com/maruel/apisdkgen/apidto"
)

const activityLogRetention = 90 * 24 * time.Hour

// Match only gateway-owned files, including raw logs and partial archives left by a crash.
var activityLogName = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-[0-9a-f]{16}\.jsonl(?:\.zst(?:\.tmp)?)?$`)

func pruneActivityLogs(dir string) error {
	entries, err := os.ReadDir(dir)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	// Both session transports cap session lifetime well below the retention period.
	cutoff := time.Now().Add(-activityLogRetention)
	var errs []error
	for _, entry := range entries {
		if !entry.Type().IsRegular() || !activityLogName.MatchString(entry.Name()) {
			continue
		}
		info, err := entry.Info()
		if err == nil && info.ModTime().Before(cutoff) {
			err = os.Remove(filepath.Join(dir, entry.Name()))
		}
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

// activityLog writes one voice session's protocol messages, so the log replays the session: client
// messages as the gateway received them and gateway messages before their delivery, both in the
// session's wire version.
type activityLog struct {
	protocol voiceapi.ProtocolVersion

	mu sync.Mutex
	f  *os.File
}

func openActivityLog(dir, sessionID string, protocol voiceapi.ProtocolVersion) (*activityLog, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("create voice activity log directory: %w", err)
	}
	path := filepath.Join(dir, time.Now().Format("2006-01-02-15-04")+"-"+sessionID+".jsonl")
	f, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0o600) //nolint:gosec // dir and session ID are gateway-controlled.
	if err != nil {
		return nil, fmt.Errorf("open voice activity log: %w", err)
	}
	return &activityLog{protocol: protocol, f: f}, nil
}

func (l *activityLog) record(source activitydata.Source, data []byte) error {
	var envelope voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &envelope); err != nil {
		return fmt.Errorf("decode voice activity message: %w", err)
	}
	switch envelope.Kind {
	case voicev3.MessageKindTranscriptDraft:
		// Drafts never enter conversation history.
		return nil
	case voicev3.MessageKindPeerPlan, voicev3.MessageKindPeerOffer, voicev3.MessageKindPeerAnswer:
		// Transport negotiation, which carries network addresses but no conversation.
		return nil
	case voicev3.MessageKindPeerData:
		// Provider wire events, relayed unread; the gateway messages derived
		// from them are recorded.
		return nil
	case voicev3.MessageKindPeerPlayback:
		// Transport statistics, ten a second; the speech events derived from
		// them are recorded.
		return nil
	case voicev3.MessageKind(voicev2.MessageKindRTCOffer), voicev3.MessageKind(voicev2.MessageKindRTCAnswer):
		// TODO(2026-12-22): delete this case with voiceapi.ProtocolV2; see its
		// removal condition. v2 renegotiation, which carries network addresses
		// but no conversation.
		return nil
	default:
	}
	record, err := json.Marshal(activitydata.Record{
		Timestamp: apidto.Now(),
		Source:    source,
		Protocol:  l.protocol.String(),
		Kind:      string(envelope.Kind),
		Message:   data,
	})
	if err != nil {
		return fmt.Errorf("marshal voice activity record: %w", err)
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.f == nil {
		return errors.New("write voice activity record: activity log is closed")
	}
	if _, err := l.f.Write(append(record, '\n')); err != nil {
		return fmt.Errorf("write voice activity record: %w", err)
	}
	return nil
}

func (l *activityLog) close() error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.f == nil {
		return nil
	}
	f := l.f
	l.f = nil
	path := f.Name()
	_, err := f.Seek(0, io.SeekStart)
	if err == nil {
		err = compressActivityLog(f, path+".zst")
	}
	if err := errors.Join(err, f.Close()); err != nil {
		return fmt.Errorf("archive voice activity log: %w", err)
	}
	return os.Remove(path)
}

// Publish the archive only after the encoder and destination have closed.
// The original remains available if compression or publication fails.
func compressActivityLog(src io.Reader, path string) error {
	tmp := path + ".tmp"
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600) //nolint:gosec // path derives from the gateway-owned session file.
	if err != nil {
		return err
	}
	defer func() { _ = os.Remove(tmp) }()
	zw, err := zstd.NewWriter(f, zstd.WithEncoderConcurrency(1), zstd.WithZeroFrames(true))
	if err != nil {
		return errors.Join(err, f.Close())
	}
	_, err = io.Copy(zw, src)
	if err := errors.Join(err, zw.Close(), f.Close()); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}
