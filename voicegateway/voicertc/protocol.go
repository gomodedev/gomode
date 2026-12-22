// Provider-neutral voice message validation, shared session policy, language and tool schemas.

package voicertc

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"slices"
	"strings"

	"github.com/maruel/genai"
	"github.com/maruel/genai/base"
	"golang.org/x/text/language"

	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/gomodedev/gomode/voicegateway/policy"
)

// errSessionClosed reports a message to a backend session that already ended.
var errSessionClosed = errors.New("session closed")

// errClientEnded is the cleanup cause of a session that the client ended with
// session.close; a backend returns it for that message.
var errClientEnded = errors.New("client ended the session")

// errClientClosed ends a WebRTC session whose client closed its data channel
// or peer connection. The gateway closes neither before canceling the session,
// and the first cause wins.
var errClientClosed = errors.New("client closed the WebRTC connection")

// checkClientMessage rejects a client message that encoding/json/v2 rejects by
// default, including invalid UTF-8 and duplicate member names, before the
// activity log or a session reads it.
func checkClientMessage(data []byte) error {
	if err := json.Unmarshal(data, new(jsontext.Value)); err != nil {
		return fmt.Errorf("decode client message: %w", err)
	}
	return nil
}

// toolArguments returns the tool.call args for model tool-call arguments:
// empty arguments become an empty object, and others must be what
// encoding/json/v2 accepts by default, without invalid UTF-8 or duplicate
// member names, because the activity log records tool.call with v2.
func toolArguments(name, args string) (jsontext.Value, error) {
	if args == "" {
		return jsontext.Value(`{}`), nil
	}
	if err := json.Unmarshal([]byte(args), new(jsontext.Value)); err != nil {
		return nil, fmt.Errorf("tool call %q arguments: %w", name, err)
	}
	return jsontext.Value(args), nil
}

func decodeGatewayMessage(data []byte, want voicev3.MessageKind, msg any) error {
	if err := json.Unmarshal(data, msg); err != nil {
		return fmt.Errorf("decode %s message: %w", want, err)
	}
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return fmt.Errorf("decode %s envelope: %w", want, err)
	}
	if got := env.Kind; got != want {
		return fmt.Errorf("decode %s message: got kind %q", want, got)
	}
	return nil
}

func clientSpeechConfig() voicev3.SpeechConfig {
	return voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient}
}

func gatewaySpeechConfig() voicev3.SpeechConfig {
	return voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway}
}

func resolveSpeech(requested *voicev3.SpeechConfig, defaults voicev3.SpeechConfig) (voicev3.SpeechConfig, error) {
	out := defaults
	if requested != nil {
		if requested.Input != "" {
			out.Input = requested.Input
		}
		if requested.Output != "" {
			out.Output = requested.Output
		}
	}
	for _, location := range []voicev3.SpeechLocation{out.Input, out.Output} {
		if location != voicev3.SpeechLocationClient && location != voicev3.SpeechLocationGateway {
			return voicev3.SpeechConfig{}, fmt.Errorf("unsupported speech location %q", location)
		}
	}
	return out, nil
}

func validateNativeSpeech(msg *voicev3.SessionSetup) error {
	if msg.RecognitionModelID != "" || msg.SynthesisModelID != "" {
		return errors.New("native audio does not support independent speech models")
	}
	speech, err := resolveSpeech(msg.Speech, gatewaySpeechConfig())
	if err != nil {
		return err
	}
	if speech != gatewaySpeechConfig() {
		return errors.New("native audio requires gateway recognition and synthesis")
	}
	return nil
}

func applySessionPolicy(msg *voicev3.SessionSetup) error {
	tag := msg.Voice.Language
	if tag == "" {
		tag = "en-US"
	}
	// Reject POSIX-style underscores; BCP 47 uses hyphens.
	if strings.Contains(tag, "_") {
		return fmt.Errorf("voice.language must be a BCP 47 language tag: %q", tag)
	}
	parsed, err := language.Parse(tag)
	lang, _, _ := parsed.Raw()
	if err != nil || lang.String() == "und" {
		return fmt.Errorf("invalid voice.language %q", tag)
	}
	msg.Voice.Language = parsed.String()
	// The policy's language line names the user's language and the reply
	// language for every backend.
	msg.Context.SystemInstruction = policy.Render(msg.Context.SystemInstruction, parsed)
	return nil
}

// rejectsOption reports whether err is a [base.ErrNotSupported] that names
// option, such as "RealtimeOptionAudio.OutputLanguage".
func rejectsOption(err error, option string) bool {
	e, ok := errors.AsType[*base.ErrNotSupported](err)
	return ok && slices.Contains(e.Options, option)
}

// baseLanguage returns the ISO 639 base subtag of a validated BCP 47 tag, such
// as "en" for "en-CA". It returns "" for a tag that applySessionPolicy rejects.
func baseLanguage(tag string) string {
	parsed, err := language.Parse(tag)
	if err != nil {
		return ""
	}
	lang, _ := parsed.Base()
	return lang.String()
}

// gatewaySessionReady builds the session.ready message the gateway core emits
// once a backend is ready.
func gatewaySessionReady() []byte {
	return mustGatewayServerMessage(&voicev3.SessionReady{
		Kind: voicev3.MessageKindSessionReady,
	})
}

func mustGatewayServerMessage(msg any) []byte {
	data, err := json.Marshal(msg)
	if err != nil {
		panic("marshal gateway message: " + err.Error())
	}
	return data
}

// genaiTools converts and validates the session's tool declarations. ReadOnly
// and Async pass through as hints; a backend without non-blocking calls runs an
// Async call as sync, as [voicev3.ToolDeclaration.Async] allows.
func genaiTools(tools []voicev3.ToolDeclaration) ([]genai.RealtimeTool, error) {
	if len(tools) == 0 {
		return nil, nil
	}
	out := make([]genai.RealtimeTool, len(tools))
	var errs []error
	for i := range tools {
		out[i].ReadOnly = tools[i].ReadOnly
		out[i].Async = tools[i].Async
		schema := genai.JSONSchema(`{"type":"object"}`)
		if len(tools[i].Parameters) != 0 {
			var schemaObject map[string]jsontext.Value
			if err := json.Unmarshal(tools[i].Parameters, &schemaObject); err != nil {
				errs = append(errs, fmt.Errorf("tool %q parameters: %w", tools[i].Name, err))
			} else if schemaObject == nil {
				errs = append(errs, fmt.Errorf("tool %q parameters must be an object schema", tools[i].Name))
			} else {
				rawType, ok := schemaObject["type"]
				if !ok {
					errs = append(errs, fmt.Errorf("tool %q parameters must have type object", tools[i].Name))
				} else {
					var typ string
					if err := json.Unmarshal(rawType, &typ); err != nil || typ != "object" {
						errs = append(errs, fmt.Errorf("tool %q parameters must have type object", tools[i].Name))
					}
				}
				// Sorted members keep each declaration byte-stable for prompt caches.
				data, err := json.Marshal(schemaObject, json.Deterministic(true))
				if err != nil {
					errs = append(errs, fmt.Errorf("tool %q parameters: %w", tools[i].Name, err))
				} else {
					schema = data
				}
			}
		}
		description := tools[i].Description
		if description == "" {
			description = tools[i].Name
		}
		out[i].ToolDef = genai.ToolDef{
			Name:                tools[i].Name,
			Description:         description,
			InputSchemaOverride: schema,
		}
		if err := out[i].ToolDef.Validate(); err != nil {
			errs = append(errs, fmt.Errorf("tool %q: %w", tools[i].Name, err))
		}
	}
	return out, errors.Join(errs...)
}

// acceptGatewayRealtimeSession checks the gateway's fixed media pipeline before
// readiness or PCM forwarding. A rejected session is closed here; a successful
// caller retains ownership. Cleanup errors are returned with the format error.
func acceptGatewayRealtimeSession(rt genai.RealtimeSession) error {
	info := rt.Info()
	if !voicegateway.ValidOpusRate(info.InputFormat.SampleRate) || info.OutputFormat != (genai.AudioFormat{SampleRate: backendOutputSampleRate}) {
		return errors.Join(fmt.Errorf("gateway requires an Opus input rate and 24000 Hz output; provider reports input %+v and output %+v: %w", info.InputFormat, info.OutputFormat, &base.ErrNotSupported{}), rt.Close())
	}
	return nil
}
