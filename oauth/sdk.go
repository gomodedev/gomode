// SDK generation specification for OAuth types.

package oauth

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// SDKAPI is the SDK generation specification for OAuth types.
//
// Immutable
//
//nolint:gosec // G101 false positive on RegisterRequest string literals
var SDKAPI = apispec.Config[string]{
	// No routes — the OAuth endpoints are RFC-defined and don't follow
	// the REST route convention. This SDK is purely for DTO type generation.
	SDKPackagePaths: map[string]struct{}{
		reflect.TypeFor[AuthorizationServerMetadata]().PkgPath(): {},
	},
	ExtraSeeds: []reflect.Type{
		// Discovery
		reflect.TypeFor[AuthorizationServerMetadata](),
		reflect.TypeFor[ProtectedResourceMetadata](),
		reflect.TypeFor[ClientIDMetadataDocument](),
		// Client registration
		reflect.TypeFor[RegisterRequest](),
		reflect.TypeFor[RegisterResponse](),
		reflect.TypeFor[UpdateClientRequest](),
		// Client-side token
		reflect.TypeFor[Token](),
		// Token
		reflect.TypeFor[TokenResponse](),
		// Introspection
		reflect.TypeFor[IntrospectionRequest](),
		reflect.TypeFor[IntrospectionResponse](),
		// Error
		reflect.TypeFor[ErrorResponse](),
		// Keys
		reflect.TypeFor[JWK](),
		reflect.TypeFor[JWKSet](),
		// PAR
		reflect.TypeFor[PARResponse](),
		// Device authorization
		reflect.TypeFor[DeviceAuthorizationRequest](),
		reflect.TypeFor[DeviceAuthorizationResponse](),
		// DPoP
		reflect.TypeFor[TokenConfirmation](),
	},
	ErrorModel: apispec.ClientErrorModel{
		TypeName:         "ErrorResponse",
		TSCodeExpr:       "err.error",
		TSMessageExpr:    "err.error_description ?? \"\"",
		TSDetailsExpr:    "undefined",
		KTCodeExpr:       "err.error",
		KTMessageExpr:    "err.error_description ?: \"\"",
		KTDetailsExpr:    "null",
		SwiftCodeExpr:    "err.error",
		SwiftMessageExpr: "err.error_description ?? \"\"",
		SwiftDetailsExpr: "nil",
	},
	AcceptBreaks: apispec.AcceptedBreaks{
		Tag: "v0.6.0",
		Breaks: []string{
			`type AuthorizationServerMetadata: field "code_challenge_methods_supported" no longer accepts null`,
			`type AuthorizationServerMetadata: field "grant_types_supported" no longer accepts null`,
			`type AuthorizationServerMetadata: field "response_types_supported" no longer accepts null`,
			`type AuthorizationServerMetadata: field "token_endpoint_auth_methods_supported" no longer accepts null`,
			`type ClientIDMetadataDocument: field "redirect_uris" no longer accepts null`,
			`type JWKSet: field "keys" no longer accepts null`,
			`type ProtectedResourceMetadata: field "authorization_servers" no longer accepts null`,
			`type RegisterRequest: field "redirect_uris" no longer accepts null`,
			`type RegisterResponse: field "redirect_uris" no longer accepts null`,
			`type Token: field "Expiry" type changed from "any" to "number"`,
			`type UpdateClientRequest: field "grant_types" no longer accepts null`,
			`type UpdateClientRequest: field "redirect_uris" no longer accepts null`,
		},
	},
	DocumentExtraSeeds: true,
	KotlinPackage:      "com.fghbuild.oauth.sdk.v1",
	APIDocTitle:        "OAuth 2.0 Types Reference",
	APIDocIntro:        "DTO types for the OAuth 2.0 authorization server. Includes discovery metadata, client registration, token responses, introspection, and device authorization types.",
	SectionComments: map[string]string{
		"AuthorizationServerMetadata": "OAuth 2.0 Authorization Server Metadata (RFC 8414)",
		"ProtectedResourceMetadata":   "OAuth 2.0 Protected Resource Metadata (RFC 9728)",
		"ClientIDMetadataDocument":    "OAuth Client ID Metadata Document",
		"RegisterRequest":             "OAuth 2.0 Dynamic Client Registration request (RFC 7591)",
		"RegisterResponse":            "OAuth 2.0 Dynamic Client Registration response (RFC 7591, 7592)",
		"UpdateClientRequest":         "OAuth 2.0 Dynamic Client Registration update (RFC 7592)",
		"Token":                       "OAuth 2.0 client-side access token (RFC 6749)",
		"TokenResponse":               "OAuth 2.0 token endpoint response (RFC 6749)",
		"IntrospectionRequest":        "OAuth 2.0 Token Introspection request (RFC 7662)",
		"IntrospectionResponse":       "OAuth 2.0 Token Introspection response (RFC 7662)",
		"ErrorResponse":               "OAuth 2.0 error response (RFC 6749 §5.2)",
		"JWK":                         "JSON Web Key (RFC 7517)",
		"JWKSet":                      "JSON Web Key Set (RFC 7517)",
		"PARResponse":                 "OAuth 2.0 Pushed Authorization Request response (RFC 9126)",
		"DeviceAuthorizationRequest":  "OAuth 2.0 Device Authorization request (RFC 8628)",
		"DeviceAuthorizationResponse": "OAuth 2.0 Device Authorization response (RFC 8628)",
		"TokenConfirmation":           "DPoP Token Confirmation (RFC 9449 §6.1)",
	},
}
