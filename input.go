// Defines the input extension that sends the wearer's yes, no, and swipes to the server whose glasses content shows.

package gomode

import (
	"errors"
	"fmt"
)

// InputExtension identifies the Go Mode extension through which a client
// sends the wearer's inputs on connected glasses to the MCP server whose
// glasses content they show. It is also the JSON-RPC method of an input
// request and the _meta key of an input target.
//
// The model never sees an input or its result: inputs pass between the
// glasses and the server alone. Adding an optional field or an [Input],
// [InputSource], or [InputSide] value is not breaking, and each party ignores
// values it does not know; any other change takes the identifier
// "com.fghbuild.gomode/input-v2".
//
// # Negotiation
//
// A server that takes input advertises the extension with an empty settings
// object in its server/discover capabilities:
//
//	"capabilities": {"extensions": {"com.fghbuild.gomode/input": {}}}
//
// A client puts the [InputDevice] settings object under this key in
// _meta["io.modelcontextprotocol/clientCapabilities"].extensions of every MCP
// request while connected glasses can produce input, beside the
// [DisplayExtension] key, and omits it otherwise:
//
//	"com.fghbuild.gomode/input": {"inputs": ["down", "no", "up", "yes"], "sources": [{"source": "head"}]}
//
// Sources are optional. Declare the sources the client can identify on input
// events from the connected device, and list sides for a source the wearer
// has on each side when the client can tell them apart. An omitted source or
// side leaves its availability unspecified. Servers use the source and side
// of each event to tell where that input came from.
//
// # Input target
//
// A tool result whose glasses blocks take input carries an [InputTarget]
// under this key in its _meta. A server adds one only when the tools/call
// request declared [InputDevice]; a client ignores one when the server does
// not advertise the extension or the request did not declare it.
//
//	"_meta": {"com.fghbuild.gomode/input": {"handle": "c1.Zm9v", "inputs": ["down", "no", "up", "yes"]}}
//
// While the client holds the result's glasses block, as [DisplayExtension]
// describes, it sends each input listed in Inputs to the server as an input
// request. Until the wearer's next turn, a new tool result, or the end of the
// voice session replaces the held block, its server owns those inputs.
//
// # Input request
//
// The request is a JSON-RPC request, not a notification, so its result can
// update the glasses. Its params carry the required MCP request _meta, the
// Handle of the newest target verbatim, the [Input], an optional
// [InputSource], and an optional [InputSide]. When the original tools/call
// request carried a conversation ID in _meta["openai/session"], the client
// sends the same ID with every input for that result and its follow-up targets.
// Over Streamable HTTP, the Mcp-Method header is the method; there is no
// Mcp-Name header.
//
//	{"jsonrpc": "2.0", "id": 7, "method": "com.fghbuild.gomode/input",
//	 "params": {"_meta": {...}, "handle": "c1.Zm9v", "input": "down", "source": "temple", "side": "left"}}
//
// The result's content holds glasses blocks, as [DisplayExtension] defines
// them, and its _meta may hold the next [InputTarget]:
//
//	{"resultType": "complete",
//	 "content": [{"type": "text", "text": "Card 2/3", "annotations": {"audience": ["user"]}}],
//	 "_meta": {"com.fghbuild.gomode/input": {"handle": "c2.YmFy", "inputs": ["down", "no", "up", "yes"]}}}
//
// The client shows the result's glasses block in place of the held one. A
// result without a target ends input for the held content; a result with no
// glasses block that the display draws ends the held content, and the glasses
// show the transcript again.
//
// The handle comes back from the client, so the server validates it, for
// example by signing the state it carries. A server without the extension
// answers -32601 (method not found); a malformed request or a handle the
// server does not accept gets -32602 (invalid params).
//
// # Client behaviour
//
// A client sends at most one input request at a time for the held content,
// with the handle of the newest target, and queues at most two more inputs,
// dropping later ones. It waits at most 5 seconds for a result. It discards
// a result that arrives after the held content changed. An error or a
// timeout ends input for the held content.
//
// An input that the held content does not take, because the target does not
// list it, there is no target, or the server does not advertise the
// extension, acts locally: [InputUp] and [InputDown] scroll held text one
// line, and [InputYes] and [InputNo] do nothing.
const InputExtension = "com.fghbuild.gomode/input"

// MaxInputHandleBytes bounds [InputTarget].Handle.
const MaxInputHandleBytes = 1024

// Input is one input of the wearer.
type Input string

// Inputs of the wearer.
const (
	// InputDown is a swipe down a temple or the ring: the next line.
	InputDown Input = "down"
	// InputNo is a shake of the head. Only glasses with a compass report it,
	// such as Even Realities G2 on Faceclaw firmware.
	InputNo Input = "no"
	// InputUp is a swipe up a temple or the ring: the previous line.
	InputUp Input = "up"
	// InputYes is a nod of the head.
	InputYes Input = "yes"
)

// InputSource is what the wearer moved or touched to give an [Input].
type InputSource string

// Input sources.
const (
	// InputSourceHead is a head movement.
	InputSourceHead InputSource = "head"
	// InputSourceRing is a ring worn on a finger, such as Even Realities R1.
	InputSourceRing InputSource = "ring"
	// InputSourceTemple is a touchpad on a temple of the glasses.
	InputSourceTemple InputSource = "temple"
)

// InputSide is the wearer's side of the [InputSource] that gave an [Input],
// when the client knows it and the wearer has one on each side, such as the
// two temples of a pair or one ring on each hand.
type InputSide string

// Input sides.
const (
	// InputSideLeft is the wearer's left.
	InputSideLeft InputSide = "left"
	// InputSideRight is the wearer's right.
	InputSideRight InputSide = "right"
)

// InputDevice lists the inputs that the connected glasses produce and the
// sources the client can identify. It is the settings object of the
// com.fghbuild.gomode/input client capability extension, whose contract
// [InputExtension] documents. Servers must ignore fields they do not know.
type InputDevice struct {
	// Inputs is not empty. A server ignores values it does not know.
	Inputs []Input `json:"inputs"`
	// Sources lists the identifiable input sources when the client knows them.
	Sources []InputSourceCapability `json:"sources,omitempty"`
}

// Validate returns an error if d lists no input.
func (d *InputDevice) Validate() error {
	if len(d.Inputs) == 0 {
		return errors.New("inputs must not be empty")
	}
	return nil
}

// InputSourceCapability describes one identifiable source of input on an
// [InputDevice].
type InputSourceCapability struct {
	// Source is the kind of input source. A server ignores values it does not know.
	Source InputSource `json:"source"`
	// Sides lists the sides when the wearer has one of this source on each
	// side and the client can distinguish them. A server ignores values it
	// does not know.
	Sides []InputSide `json:"sides,omitempty"`
}

// InputTarget routes the wearer's inputs on held glasses content to the
// server that sent it. It is the value of _meta["com.fghbuild.gomode/input"]
// on a tool result or an input result, as [InputExtension] documents.
type InputTarget struct {
	// Handle is opaque to the client, which returns it verbatim in the next
	// input request. It holds 1 to [MaxInputHandleBytes] bytes.
	Handle string `json:"handle"`
	// Inputs lists the inputs the content takes; it is not empty. A client
	// ignores values it does not know.
	Inputs []Input `json:"inputs"`
}

// Validate returns an error if t is not a well-formed target.
func (t *InputTarget) Validate() error {
	var errs []error
	if err := ValidateInputHandle(t.Handle); err != nil {
		errs = append(errs, err)
	}
	if len(t.Inputs) == 0 {
		errs = append(errs, errors.New("inputs must not be empty"))
	}
	return errors.Join(errs...)
}

// ValidateInputHandle returns an error if h is not a well-formed
// [InputTarget].Handle.
func ValidateInputHandle(h string) error {
	if h == "" || len(h) > MaxInputHandleBytes {
		return fmt.Errorf("handle of %d bytes must hold 1 to %d", len(h), MaxInputHandleBytes)
	}
	return nil
}
