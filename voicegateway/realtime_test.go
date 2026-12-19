// Tests realtime pipeline defaults and native runtime bounds.

package voicegateway

import (
	"cmp"
	"strings"
	"testing"

	"github.com/maruel/genai/providers/openairesponses"
)

const testRealtimeModel = "LiquidAI/LFM3-Audio-2B-GGUF/LFM3-Audio-2B-Q4_K_M.gguf"

func TestRealtimeConfig(t *testing.T) {
	t.Parallel()
	t.Run("Codex authentication cannot serve native audio", func(t *testing.T) {
		t.Parallel()
		cfg := RealtimeConfig{Provider: "openai", Auth: openairesponses.AuthCodex, Model: "gpt-6-luna"}
		if err := cfg.validate(); err == nil || !strings.Contains(err.Error(), "realtime.auth=codex") {
			t.Fatalf("native audio validation = %v", err)
		}
	})
	t.Run("Resolve", func(t *testing.T) {
		t.Parallel()
		managed := ModelConfig{Provider: "llamacpp", Server: ModelServerManaged, Model: testRealtimeModel}
		t.Run("defaults", func(t *testing.T) {
			t.Parallel()
			cfg := Config{Realtime: []RealtimeConfig{
				{ID: "managed", Label: "Managed", ModelConfig: managed, Staged: true, ContextSize: 32768},
				{ID: "remote", Label: "Remote", Provider: "llamacpp", Server: "http://127.0.0.1:8080", Model: "remote"},
				{ID: "cloud", Label: "Cloud", Provider: "gemini", Model: "gemini-3.8-live"},
			}}
			out, err := cfg.Resolve()
			if err != nil {
				t.Fatal(err)
			}
			got := out.Realtime
			if got[0].Slots != DefaultSlots || got[0].Effort != "medium" {
				t.Fatalf("managed = %+v", got[0])
			}
			if got[1].Slots != DefaultSlots || got[1].ContextSize != 0 {
				t.Fatalf("operator server = %+v", got[1])
			}
			if got[2].Slots != 0 || got[2].ContextSize != 0 {
				t.Fatalf("cloud = %+v", got[2])
			}
			if cfg.Realtime[0].Slots != 0 {
				t.Fatal("Resolve changed declarations")
			}
		})
		t.Run("managed requires context size", func(t *testing.T) {
			t.Parallel()
			cfg := Config{Realtime: []RealtimeConfig{{Label: "Managed", ModelConfig: managed}}}
			if _, err := cfg.Resolve(); err == nil || !strings.Contains(err.Error(), "realtime.context_size is required") {
				t.Fatalf("Resolve = %v", err)
			}
		})
		t.Run("cloud rejects llama.cpp settings", func(t *testing.T) {
			t.Parallel()
			cfg := Config{Realtime: []RealtimeConfig{{Label: "Cloud", Provider: "gemini", Model: "gemini-3.8-live", Slots: 2}}}
			if _, err := cfg.Resolve(); err == nil || !strings.Contains(err.Error(), "require provider llamacpp") {
				t.Fatalf("Resolve = %v", err)
			}
		})
	})
	t.Run("media", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			cfg := Config{Realtime: []RealtimeConfig{
				{ID: "gateway", Label: "Gateway", Provider: "openai", Model: "gpt-live-1.2"},
				{ID: "provider", Label: "Provider", Provider: "openai", Model: "gpt-live-1.2", Media: RealtimeMediaProvider},
			}}
			out, err := cfg.Resolve()
			if err != nil {
				t.Fatal(err)
			}
			if out.Realtime[0].Media != RealtimeMediaGateway || out.Realtime[1].Media != RealtimeMediaProvider {
				t.Fatalf("media = %q and %q", out.Realtime[0].Media, out.Realtime[1].Media)
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				c    RealtimeConfig
				want string
			}{
				{RealtimeConfig{Provider: "openai", Model: "gpt-live-1.2", Media: "client"}, `realtime.media must be "gateway" or "provider"`},
				{RealtimeConfig{Provider: "llamacpp", Server: "http://localhost", Model: "m", Slots: 1, Media: RealtimeMediaProvider}, "requires a hosted provider"},
			} {
				if err := tc.c.validate(); err == nil || !strings.Contains(err.Error(), tc.want) {
					t.Fatalf("validate(%+v) = %v, want %q", tc.c, err, tc.want)
				}
			}
		})
	})
	t.Run("validate", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				c     RealtimeConfig
				model string
			}{
				{RealtimeConfig{Server: "http://127.0.0.1:8080", Slots: 1}, testRealtimeModel},
				{RealtimeConfig{Slots: 2, ContextSize: 8192}, testRealtimeModel},
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, "LiquidAI/LFM3-Audio-2B-GGUF"},
			} {
				tc.c.ModelConfig = ModelConfig{Provider: "llamacpp", Server: cmp.Or(tc.c.Server, ModelServerManaged), Model: tc.model}
				if err := tc.c.validate(); err != nil {
					t.Fatalf("rejected configuration %+v model %q: %v", tc.c, tc.model, err)
				}
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				c     RealtimeConfig
				model string
			}{
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, ""},
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, "LiquidAI"},
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, "LiquidAI/"},
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, "LiquidAI/LFM3-Audio-2B-GGUF/"},
				{RealtimeConfig{Slots: 1, ContextSize: 65536}, "LiquidAI/LFM3-Audio-2B-GGUF/sub/file.gguf"},
				{RealtimeConfig{Slots: 1}, testRealtimeModel},
				{RealtimeConfig{Slots: 1, ContextSize: 131073}, testRealtimeModel},
				{RealtimeConfig{Server: "ftp://localhost", Slots: 1}, ""},
				{RealtimeConfig{Server: "http://localhost", Slots: 1, ContextSize: 8192}, ""},
				{RealtimeConfig{Server: "http://localhost"}, ""},
				{RealtimeConfig{Server: "http://localhost", Slots: 17}, ""},
				{RealtimeConfig{Slots: 1, ContextSize: 65536, CacheDir: "relative"}, testRealtimeModel},
				{RealtimeConfig{Server: "http://localhost", Slots: 1, MaxOutputTokens: 2147483648}, ""},
			} {
				tc.c.ModelConfig = ModelConfig{Provider: "llamacpp", Server: cmp.Or(tc.c.Server, ModelServerManaged), Model: tc.model}
				if err := tc.c.validate(); err == nil {
					t.Fatalf("accepted invalid configuration: %+v model %q", tc.c, tc.model)
				}
			}
		})
	})
}
