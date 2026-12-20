// SDK generation specification for the Go Mode service discovery API.

package gomode

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

//go:generate go run ./internal/cmd/gen-sdk

// SDKAPI is the SDK generation specification for the Go Mode service discovery API.
//
// Immutable.
var SDKAPI = apispec.Config[string]{
	Routes: []apispec.Route{
		{
			Name:                   "getSettings",
			Doc:                    "Returns Go Mode service compatibility settings.",
			Method:                 "GET",
			Path:                   settingsPath,
			Category:               "Settings",
			Resp:                   reflect.TypeFor[Settings](),
			SkipContentNegotiation: true,
		},
	},
	SDKPackagePaths: []string{
		reflect.TypeFor[Settings]().PkgPath(),
	},
	ExtraSeeds: []reflect.Type{
		reflect.TypeFor[ClientExtensions](),
		reflect.TypeFor[ConversationContext](),
		reflect.TypeFor[ConversationResultMeta](),
		reflect.TypeFor[InputSide](),
		reflect.TypeFor[InputSource](),
		reflect.TypeFor[InputTarget](),
		reflect.TypeFor[SkillFrontmatter](),
		reflect.TypeFor[Widget](),
	},
	DocumentExtraSeeds: true,
	KotlinPackage:      "com.fghbuild.gomode.sdk.v1",
	APIDocTitle:        "Go Mode Service Discovery API Reference",
	APIDocIntro: "Service-neutral JSON discovery manifest served publicly at `/.well-known/gomode.json` for Go Mode Android bootstrap. " +
		"Clients must only accept `apiVersion` values they explicitly support and must require `webShell.bridgeVersion` to match the native bridge they implement.",
	AcceptBreaks: apispec.AcceptedBreaks{
		Tag: "v0.6.0",
		Breaks: []string{
			`type ConversationContext: field "dependencies" no longer accepts null`,
			`type ErrorBody: removed`,
			`type ErrorResponse: field "error" type changed from "ErrorBody" to "ErrorDetails"`,
			`type ResourceDependency: field "uris" no longer accepts null`,
			`type SkillGoMode: field "mcpServers" no longer accepts null`,
			`type SkillMCPServer: field "tools" no longer accepts null`,
		},
	},
}
