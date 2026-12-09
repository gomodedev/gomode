// Prepares a saved server's MCP endpoint and calls it, as Android's service catalog does for a participant.

package voiceeval

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/url"
	"strings"

	schemavalidator "github.com/santhosh-tekuri/jsonschema/v6"

	"github.com/gomodedev/gomode/mcp"
)

// service is a saved server whose MCP endpoint the conversation prepared at its start.
type service struct {
	Server

	endpoint        string
	protocolVersion string
	// instructions are the server/discover instructions.
	instructions string
	// tools are the tools/list tools, in order.
	tools     []mcp.ToolDescriptor
	validator *validator
}

// validator checks tool arguments against their JSON Schemas, as Android's ToolCallValidator does.
type validator struct {
	// schemas are the compiled input schemas by tool name.
	schemas map[string]*schemavalidator.Schema
}

func newValidator(schemas map[string]jsontext.Value) (*validator, error) {
	compiler := schemavalidator.NewCompiler()
	v := &validator{schemas: make(map[string]*schemavalidator.Schema, len(schemas))}
	for name, schema := range schemas {
		doc, err := schemavalidator.UnmarshalJSON(bytes.NewReader(schema))
		if err != nil {
			return nil, fmt.Errorf("%s: %w", name, err)
		}
		loc := "https://voiceeval.invalid/tools/" + url.PathEscape(name)
		if err := compiler.AddResource(loc, doc); err != nil {
			return nil, fmt.Errorf("%s: %w", name, err)
		}
		if v.schemas[name], err = compiler.Compile(loc); err != nil {
			return nil, fmt.Errorf("%s: %w", name, err)
		}
	}
	return v, nil
}

// validate returns the model-facing reason args do not match name's schema, or "".
func (v *validator) validate(name string, args jsontext.Value) string {
	schema := v.schemas[name]
	if schema == nil {
		return "Unknown tool. Use an advertised tool name."
	}
	value, err := schemavalidator.UnmarshalJSON(bytes.NewReader(args))
	if err != nil {
		return "Invalid arguments: " + err.Error() + ". Correct the call using its schema."
	}
	err = schema.Validate(value)
	if err == nil {
		return ""
	}
	var invalid *schemavalidator.ValidationError
	if !errors.As(err, &invalid) {
		return "Invalid arguments: " + err.Error() + ". Correct the call using its schema."
	}
	var leaves []string
	for _, unit := range invalid.BasicOutput().Errors {
		if unit.Error != nil && len(leaves) < 3 {
			leaves = append(leaves, truncate(unit.InstanceLocation+": "+unit.Error.String(), 300))
		}
	}
	return "Invalid arguments: " + strings.Join(leaves, "; ") + ". Correct the call using its schema."
}

// errorResult is a tool result that reports message to the model.
func errorResult(message string) jsontext.Value {
	return mustMarshal(map[string]string{"error": message})
}

func truncate(s string, n int) string {
	if r := []rune(s); len(r) > n {
		return string(r[:n])
	}
	return s
}

// mustMarshal encodes values built from JSON-safe types, so encoding cannot fail.
func mustMarshal(v any) jsontext.Value {
	data, err := json.Marshal(v, json.Deterministic(true))
	if err != nil {
		panic(err)
	}
	return data
}
