// Realtime audio pipeline configuration and native llama.cpp runtime bounds.

package voicegateway

import (
	"errors"
	"os"
	"path/filepath"
	"strings"

	"github.com/maruel/genai/providers/openairesponses"
)

// RealtimeConfig configures a native audio pipeline. For llama.cpp, endpoint
// capacity is an operator-declared reservation limit, not discovery.
type RealtimeConfig struct {
	ModelConfig

	ID    string
	Label string

	// Staged uses llama.cpp chat generation with audio input and thinking,
	// followed by speech synthesis on the same model instead of realtime output.
	// Resolve selects effort "medium" when omitted.
	Staged bool

	// CacheDir and Threads apply to a [ModelServerManaged] server only.
	CacheDir string
	Threads  int
	// Slots is 1 to 16; Resolve selects [DefaultSlots] when omitted. It sizes
	// a managed server and, with either server form, bounds the sessions the
	// gateway reserves on it.
	Slots int
	// ContextSize is tokens per slot, 512 to 131072, and is required for a
	// [ModelServerManaged] server and rejected otherwise. A realtime
	// conversation that outgrows it ends.
	ContextSize     int
	MaxOutputTokens int64
	// Media selects the remote end of the client's media peer. Empty means
	// [RealtimeMediaGateway].
	Media RealtimeMedia
}

// CacheDirectory returns the configured managed runtime cache or its platform default.
func (c *RealtimeConfig) CacheDirectory() (string, error) {
	if c.CacheDir != "" {
		return c.CacheDir, nil
	}
	base, err := os.UserCacheDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(base, "gomode", "llama-realtime"), nil
}

// RealtimeMedia selects where a realtime choice's audio flows.
type RealtimeMedia string

const (
	// RealtimeMediaGateway streams audio between the client and the gateway,
	// which streams it to the model.
	RealtimeMediaGateway RealtimeMedia = "gateway"
	// RealtimeMediaProvider streams audio between the client and the
	// provider over WebRTC, while the gateway keeps the provider's key, posts
	// the client's offer and controls the conversation. The gateway checks at
	// startup that the provider accepts WebRTC peers for the model: genai's
	// openai provider does for gpt-realtime-* and gpt-live-* models, its
	// gemini provider for gemini-live-duplex-* models, its alibaba provider for
	// qwen-audio-3.1-live outside the US region, and its moss provider for
	// moss-live-* models.
	RealtimeMediaProvider RealtimeMedia = "provider"
)

func validRealtimeModel(model string) bool {
	parts := strings.SplitN(model, "/", 3)
	if len(parts) < 2 || parts[0] == "" || parts[1] == "" {
		return false
	}
	return len(parts) < 3 || (parts[2] != "" && !strings.Contains(parts[2], "/"))
}

func (c *RealtimeConfig) validate() error {
	if c.Auth == openairesponses.AuthCodex {
		return errors.Join(c.ModelConfig.validate("realtime"), errors.New("realtime.auth=codex does not support native audio"))
	}
	errs := []error{c.ModelConfig.validate("realtime")}
	switch c.Media {
	case "", RealtimeMediaGateway:
	case RealtimeMediaProvider:
		if c.Provider == "llamacpp" {
			errs = append(errs, errors.New(`realtime.media = "provider" requires a hosted provider`))
		}
	default:
		errs = append(errs, errors.New(`realtime.media must be "gateway" or "provider"`))
	}
	if c.Provider != "llamacpp" {
		if c.Staged || c.CacheDir != "" || c.Threads != 0 || c.Slots != 0 || c.ContextSize != 0 || c.MaxOutputTokens != 0 {
			errs = append(errs, errors.New("realtime staged, cache_dir, threads, slots, context_size and max_output_tokens require provider llamacpp"))
		}
		return errors.Join(errs...)
	}
	if c.Server != ModelServerManaged {
		if c.Threads != 0 {
			errs = append(errs, errors.New(`realtime.threads requires server = "managed"`))
		}
		if c.CacheDir != "" {
			errs = append(errs, errors.New(`realtime.cache_dir requires server = "managed"`))
		}
		if c.ContextSize != 0 {
			errs = append(errs, errors.New(`realtime.context_size requires server = "managed"`))
		}
	} else {
		if !validRealtimeModel(c.Model) {
			errs = append(errs, errors.New("realtime model must be a HuggingFace Author/Repo or Author/Repo/Filename"))
		}
		if c.ContextSize == 0 {
			errs = append(errs, errors.New("realtime.context_size is required for a managed llama.cpp server"))
		} else if c.ContextSize < 512 || c.ContextSize > 131072 {
			errs = append(errs, errors.New("realtime.context_size must be between 512 and 131072"))
		}
	}
	if c.Slots < 1 || c.Slots > 16 {
		errs = append(errs, errors.New("realtime.slots must be between 1 and 16"))
	}
	if c.Threads < 0 || c.Threads > 1024 {
		errs = append(errs, errors.New("realtime.threads must be between 0 and 1024"))
	}
	if c.MaxOutputTokens < 0 || c.MaxOutputTokens > 2147483647 {
		errs = append(errs, errors.New("invalid realtime.max_output_tokens"))
	}
	if c.CacheDir != "" && !filepath.IsAbs(c.CacheDir) {
		errs = append(errs, errors.New("realtime.cache_dir must be absolute"))
	}
	return errors.Join(errs...)
}
