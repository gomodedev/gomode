// Test doubles: FakeRegistry for mcp Registry and SubscriptionRegistry

// Package mcptest provides shared test doubles for the mcp package's interfaces.
package mcptest

import (
	"context"
	"iter"

	"github.com/invopop/jsonschema"

	"github.com/gomodedev/gomode/mcp"
)

// FakeRegistry is a minimal [mcp.Registry]: it advertises one "echo" tool and one
// "example://tasks" resource, enough to exercise protocol envelopes. Set CallErr,
// CallResult, ListErr, or ReadErr to customize a tool or resource response.
type FakeRegistry struct {
	CallErr    error
	CallResult *mcp.RawToolResult
	ListErr    error
	ReadErr    error
}

// Instructions implements [mcp.Registry].
func (FakeRegistry) Instructions(context.Context, *mcp.RequestMeta) (string, error) {
	return "be helpful", nil
}

// Tools implements [mcp.Registry].
func (FakeRegistry) Tools(context.Context, *mcp.RequestMeta) ([]mcp.ToolDescriptor, error) {
	return []mcp.ToolDescriptor{{
		Name:        "echo",
		Description: "Echo the input back",
		InputSchema: &jsonschema.Schema{Type: "object"},
	}}, nil
}

// CallTool implements [mcp.Registry].
func (f FakeRegistry) CallTool(_ context.Context, params *mcp.ToolsCallParams) (mcp.RawToolResult, error) {
	if f.CallErr != nil {
		return mcp.RawToolResult{}, f.CallErr
	}
	if params.Name != "echo" {
		return mcp.RawToolResult{}, mcp.ErrInvalidParams("unknown tool: %s", params.Name)
	}
	if f.CallResult != nil {
		return *f.CallResult, nil
	}
	return mcp.RawToolResult{Structured: mcp.TextOutput{Result: "ok"}}, nil
}

// ListResources implements [mcp.Registry].
func (f FakeRegistry) ListResources(context.Context, string) (mcp.ResourcesListResult, error) {
	if f.ListErr != nil {
		return mcp.ResourcesListResult{}, f.ListErr
	}
	return mcp.ResourcesListResult{
		ResultType: mcp.ResultTypeComplete,
		Resources:  []mcp.ResourceDescriptor{{URI: "example://tasks", Name: "tasks", MimeType: "application/json"}},
	}, nil
}

// Resources implements [mcp.Registry].
func (FakeRegistry) Resources(context.Context) iter.Seq2[mcp.ResourceDescriptor, error] {
	return func(yield func(mcp.ResourceDescriptor, error) bool) {
		yield(mcp.ResourceDescriptor{URI: "example://tasks", Name: "tasks", MimeType: "application/json"}, nil)
	}
}

// ReadResource implements [mcp.Registry].
func (f FakeRegistry) ReadResource(_ context.Context, params *mcp.ResourcesReadParams) (mcp.ResourcesReadResult, error) {
	if f.ReadErr != nil {
		return mcp.ResourcesReadResult{}, f.ReadErr
	}
	return mcp.ResourceJSON(params.URI, map[string]any{"ok": true})
}

// SubscribeResourceUpdates implements [mcp.SubscriptionRegistry].
func (FakeRegistry) SubscribeResourceUpdates(context.Context, *mcp.SubscriptionsListenParams) (iter.Seq2[mcp.ResourceUpdate, error], error) {
	return func(func(mcp.ResourceUpdate, error) bool) {}, nil
}

// Ensure the fake satisfies the interface at compile time.
var _ mcp.Registry = FakeRegistry{}
var _ mcp.SubscriptionRegistry = FakeRegistry{}
