// Single-model LFM3 audio input, text reasoning and tools for staged sessions.

package voicertc

// stagedLlamaSession reserves the same operator-declared session capacity as
// native realtime. Chat and TTS share the loaded model but never hold a slot
// while waiting on host tools.
type stagedLlamaSession struct {
	backendSession

	slots chan struct{}
}

func (s *stagedLlamaSession) close() error {
	err := s.backendSession.close()
	<-s.slots
	return err
}
