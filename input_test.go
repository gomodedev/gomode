// Tests for the input extension's targets and client capability settings.

package gomode

import (
	"encoding/json/v2"
	"reflect"
	"strings"
	"testing"
)

func TestInputTarget(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		data := `{"handle":"c1.Zm9v","inputs":["down","no","up","yes"]}`
		var got InputTarget
		if err := json.Unmarshal([]byte(data), &got); err != nil {
			t.Fatal(err)
		}
		want := InputTarget{Handle: "c1.Zm9v", Inputs: []Input{InputDown, InputNo, InputUp, InputYes}}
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
		long := InputTarget{Handle: strings.Repeat("h", MaxInputHandleBytes), Inputs: []Input{"blink"}}
		if err := long.Validate(); err != nil {
			t.Fatalf("a %d-byte handle with an unknown input: %v", MaxInputHandleBytes, err)
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct {
			name   string
			target InputTarget
			want   string
		}{
			{"empty handle", InputTarget{Inputs: []Input{InputYes}}, "handle of 0 bytes"},
			{"long handle", InputTarget{Handle: strings.Repeat("h", MaxInputHandleBytes+1), Inputs: []Input{InputYes}}, "handle of 1025 bytes"},
			{"no inputs", InputTarget{Handle: "h"}, "inputs must not be empty"},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				if err := tc.target.Validate(); err == nil || !strings.Contains(err.Error(), tc.want) {
					t.Fatalf("Validate = %v, want error containing %q", err, tc.want)
				}
			})
		}
	})
}

func TestClientExtensions(t *testing.T) {
	t.Parallel()
	e := ClientExtensions{
		Display: &Display{Width: 576, Height: 288, Shape: DisplayShapeRectangle, ColorSpace: DisplayColorSpaceLuminance, BitsPerPixel: 4},
		Input:   &InputDevice{Inputs: []Input{InputDown, InputUp, InputYes}},
	}
	got, err := json.Marshal(&e)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"com.fghbuild.gomode/display":{"width":576,"height":288,"shape":"rectangle","colorSpace":"luminance","bitsPerPixel":4},"com.fghbuild.gomode/input":{"inputs":["down","up","yes"]}}`
	if string(got) != want {
		t.Fatalf("encoded %s, want %s", got, want)
	}
}
