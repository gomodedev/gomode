// Tests for the widget resource's bounds and its JSON shape.

package gomode

import (
	"bytes"
	"encoding/base64"
	"encoding/json/v2"
	"image"
	"image/png"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestWidget(t *testing.T) {
	t.Parallel()
	icon := widgetIcon(t, 16, 16)
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		data := `{"items":[{"icon":"` + icon + `","text":"3"},{"icon":"` + icon + `","text":""}]}`
		var got Widget
		if err := json.Unmarshal([]byte(data), &got); err != nil {
			t.Fatal(err)
		}
		want := Widget{Items: []WidgetItem{{Icon: icon, Text: "3"}, {Icon: icon}}}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("decoded %+v, want %+v", got, want)
		}
		if err := got.Validate(); err != nil {
			t.Fatal(err)
		}
		encoded, err := json.Marshal(&got)
		if err != nil || string(encoded) != data {
			t.Fatalf("encoded %s, %v; want %s", encoded, err, data)
		}
		for _, w := range []Widget{
			{Items: []WidgetItem{}},
			{Items: slices.Repeat([]WidgetItem{{Icon: widgetIcon(t, MaxWidgetIconSide, 1), Text: strings.Repeat("é", MaxWidgetTextRunes)}}, MaxWidgetItems)},
		} {
			if err := w.Validate(); err != nil {
				t.Fatalf("%+v: %v", w, err)
			}
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		big := WidgetIconPrefix + base64.StdEncoding.EncodeToString(make([]byte, MaxWidgetIconBytes+1))
		for _, tc := range []struct {
			name string
			item WidgetItem
			want string
		}{
			{"no icon", WidgetItem{Text: "3"}, "must start with"},
			{"other type", WidgetItem{Icon: strings.Replace(icon, "png", "gif", 1)}, "must start with"},
			{"not base64", WidgetItem{Icon: WidgetIconPrefix + "AAA!"}, "illegal base64"},
			{"unpadded", WidgetItem{Icon: WidgetIconPrefix + "AA"}, "illegal base64"},
			{"line break", WidgetItem{Icon: WidgetIconPrefix + "\n" + strings.TrimPrefix(icon, WidgetIconPrefix)}, "line break"},
			{"not PNG", WidgetItem{Icon: WidgetIconPrefix + base64.StdEncoding.EncodeToString([]byte("GIF89a"))}, "not a PNG"},
			{"large PNG", WidgetItem{Icon: big}, "exceeds 4096 bytes"},
			{"wide icon", WidgetItem{Icon: widgetIcon(t, MaxWidgetIconSide+1, 1)}, "65x1 pixels"},
			{"tall icon", WidgetItem{Icon: widgetIcon(t, 1, MaxWidgetIconSide+1)}, "1x65 pixels"},
			{"long text", WidgetItem{Icon: icon, Text: strings.Repeat("9", MaxWidgetTextRunes+1)}, "9 code points"},
			{"line feed", WidgetItem{Icon: icon, Text: "1\n2"}, "control character"},
			{"invalid UTF-8", WidgetItem{Icon: icon, Text: "\xff"}, "not UTF-8"},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				w := Widget{Items: []WidgetItem{tc.item}}
				if err := w.Validate(); err == nil || !strings.Contains(err.Error(), tc.want) {
					t.Fatalf("Validate = %v, want error containing %q", err, tc.want)
				}
			})
		}
		t.Run("too many items", func(t *testing.T) {
			t.Parallel()
			w := Widget{Items: slices.Repeat([]WidgetItem{{Icon: icon}}, MaxWidgetItems+1)}
			if err := w.Validate(); err == nil || !strings.Contains(err.Error(), "5 items exceed 4") {
				t.Fatalf("Validate = %v", err)
			}
		})
	})
}

// widgetIcon returns a widget icon of a w by h PNG.
func widgetIcon(t *testing.T, w, h int) string {
	var b bytes.Buffer
	if err := png.Encode(&b, image.NewGray(image.Rect(0, 0, w, h))); err != nil {
		t.Fatal(err)
	}
	return WidgetIconPrefix + base64.StdEncoding.EncodeToString(b.Bytes())
}
