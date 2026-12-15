// Defines the widget resource through which an MCP server shows a few icons and short texts beside the glasses clock.

package gomode

import (
	"bytes"
	"encoding/base64"
	"errors"
	"fmt"
	"image/png"
	"strings"
	"unicode"
	"unicode/utf8"
)

// WidgetResourceURI is the well-known MCP resource through which a server
// shows a [Widget], a few icons each followed by a short text, beside the
// clock on the glasses voice screen.
//
// A server that shows a widget lists the resource in resources/list with
// mimeType "application/json" or no mimeType, and serves the [Widget] as the
// text of the content of this URI in resources/read. A client subscribes to
// it, as to the other resources it follows, when the server's resources
// capability declares subscribe, and reads it again on each
// notifications/resources/updated for this URI. It also reads it when each
// voice conversation starts monitoring the server, and again when it
// reconnects or the resource list changes; without subscribe, those are its
// only reads. A server notifies on each change it wants shown.
// A resources/list that no longer lists the URI withdraws the widget.
//
// The model never sees the widget: the client does not add it to the
// conversation's context, even when its descriptor carries
// [ModelContextMetaKey].
//
// # Client behaviour
//
// The client shows the widget of the server the voice session talks to, the
// active server, while the glasses show the voice screen. Glasses that draw
// no images, such as Even Realities G2 with stock firmware, and the web
// client show no clock and no widget.
//
// The client draws the items left of the clock, on the clock's row, in their
// order and ending a gap before the clock. It scales each icon to the
// clock's text size in height, keeping its aspect ratio, and draws its
// colours as it draws a glasses image block (see [DisplayExtension]). It
// draws each text after its icon at the clock's size. When the row cannot
// hold every item, the client drops whole items from the end; it never
// shrinks the conversation's rows or the room of the voice status for them.
// Where the status shares the clock's row, the widget takes only the room
// the status's words leave on it, so a longer status can hide items.
//
// An absent resource, a failed read, an empty list, or content that
// [Widget.Validate] rejects shows nothing. Adding an optional field is not
// breaking; any other change takes the URI "gomode://widget-v2".
//
// Example content:
//
//	{"items": [{"icon": "data:image/png;base64,iVBORw0KGgo…", "text": "3"}]}
const WidgetResourceURI = "gomode://widget"

// Bounds of a [Widget].
const (
	// MaxWidgetItems bounds [Widget.Items].
	MaxWidgetItems = 4
	// MaxWidgetTextRunes bounds [WidgetItem.Text] in Unicode code points.
	MaxWidgetTextRunes = 8
	// MaxWidgetIconBytes bounds the PNG that [WidgetItem.Icon] encodes.
	MaxWidgetIconBytes = 4096
	// MaxWidgetIconSide bounds each side of the [WidgetItem.Icon] image, in
	// pixels.
	MaxWidgetIconSide = 64
)

// WidgetIconPrefix starts every [WidgetItem.Icon]: a PNG data URI in
// standard, padded base64.
const WidgetIconPrefix = "data:image/png;base64,"

// Widget is the content of [WidgetResourceURI], whose contract the constant
// documents. Clients ignore fields they do not know.
type Widget struct {
	// Items holds 0 to 4 ([MaxWidgetItems]) items, drawn in order from the
	// left.
	Items []WidgetItem `json:"items"`
}

// Validate returns an error if w breaks a bound of [WidgetResourceURI].
func (w *Widget) Validate() error {
	var errs []error
	if len(w.Items) > MaxWidgetItems {
		errs = append(errs, fmt.Errorf("%d items exceed %d", len(w.Items), MaxWidgetItems))
	}
	for i := range w.Items {
		if err := w.Items[i].Validate(); err != nil {
			errs = append(errs, fmt.Errorf("item %d: %w", i, err))
		}
	}
	return errors.Join(errs...)
}

// WidgetItem is one icon and the text after it.
type WidgetItem struct {
	// Icon is "data:image/png;base64," ([WidgetIconPrefix]) followed by a
	// PNG in standard, padded base64, of at most 4096 bytes
	// ([MaxWidgetIconBytes]), each side from 1 to 64 pixels
	// ([MaxWidgetIconSide]).
	Icon string `json:"icon"`
	// Text is at most 8 code points ([MaxWidgetTextRunes]) on one line,
	// without control characters, such as a count. It may be empty.
	Text string `json:"text"`
}

// Validate returns an error if i breaks a bound of [WidgetResourceURI].
func (i *WidgetItem) Validate() error {
	var errs []error
	if err := validateWidgetIcon(i.Icon); err != nil {
		errs = append(errs, fmt.Errorf("icon: %w", err))
	}
	switch {
	case !utf8.ValidString(i.Text):
		errs = append(errs, errors.New("text is not UTF-8"))
	case utf8.RuneCountInString(i.Text) > MaxWidgetTextRunes:
		errs = append(errs, fmt.Errorf("text of %d code points exceeds %d", utf8.RuneCountInString(i.Text), MaxWidgetTextRunes))
	case strings.ContainsFunc(i.Text, unicode.IsControl):
		errs = append(errs, errors.New("text holds a control character"))
	}
	return errors.Join(errs...)
}

func validateWidgetIcon(icon string) error {
	data, ok := strings.CutPrefix(icon, WidgetIconPrefix)
	if !ok {
		return fmt.Errorf("must start with %q", WidgetIconPrefix)
	}
	// Go's decoder skips line breaks; the contract, and clients, take none.
	if strings.ContainsAny(data, "\r\n") {
		return errors.New("base64 holds a line break")
	}
	if base64.StdEncoding.DecodedLen(len(data)) > MaxWidgetIconBytes+2 {
		return fmt.Errorf("PNG exceeds %d bytes", MaxWidgetIconBytes)
	}
	b, err := base64.StdEncoding.DecodeString(data)
	if err != nil {
		return err
	}
	if len(b) > MaxWidgetIconBytes {
		return fmt.Errorf("PNG of %d bytes exceeds %d bytes", len(b), MaxWidgetIconBytes)
	}
	c, err := png.DecodeConfig(bytes.NewReader(b))
	if err != nil {
		return fmt.Errorf("not a PNG: %w", err)
	}
	if c.Width < 1 || c.Width > MaxWidgetIconSide || c.Height < 1 || c.Height > MaxWidgetIconSide {
		return fmt.Errorf("%dx%d pixels exceed %d a side", c.Width, c.Height, MaxWidgetIconSide)
	}
	return nil
}
