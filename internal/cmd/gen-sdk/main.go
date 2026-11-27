// Command gen-sdk generates versioned Go Mode protocol SDK packages.
//
// It writes TypeScript, Kotlin, and Swift clients and an API.<version>.md reference under
// sdk/<family> for discovery and SKILL.md frontmatter (gomode v1), MCP (v1), OAuth (v1), and the
// voice gateway (v2). Imports name their version: TypeScript exports
// @gomodedev/gomode/sdk/<family>/<version>/*, Kotlin packages end in .sdk.v1 or .sdk.v2, and Swift
// library products are GoModeSDKV1, MCPSDKV1, OAuthSDKV1, and VoiceGatewaySDKV2.
//
// It also writes schema.json in each persisted data/vN package from the
// package's Storage specification.
package main

import (
	"bytes"
	"flag"
	"fmt"
	"os"

	"github.com/gomodedev/gomode"
	geoipv1 "github.com/gomodedev/gomode/httpserver/geoip/data/v1"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/oauth"
	oauthv5 "github.com/gomodedev/gomode/oauth/oauthserver/data/v5"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	configv1 "github.com/gomodedev/gomode/voicegateway/data/v1"
	"github.com/gomodedev/gomode/voicegateway/policy"
	activityv1 "github.com/gomodedev/gomode/voicegateway/voicertc/data/v1"
	"github.com/maruel/apisdkgen"
)

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "gen-sdk:", err)
		os.Exit(1)
	}
}

func run() error {
	check := flag.Bool("check", false, "verify generated SDKs, storage schemas, and assets without writing them")
	flag.Parse()
	for _, api := range []apisdkgen.API{
		apisdkgen.NewAPI("sdk/gomode", "GoModeSDK",
			apisdkgen.NewVersion("v1", ".", gomode.SDKAPI)),
		apisdkgen.NewAPI("sdk/mcp", "MCPSDK",
			apisdkgen.NewVersion("v1", "mcp", mcp.SDKAPI)),
		apisdkgen.NewAPI("sdk/oauth", "OAuthSDK",
			apisdkgen.NewVersion("v1", "oauth", oauth.SDKAPI)),
		apisdkgen.NewAPI("sdk/voicegateway", "VoiceGatewaySDK",
			apisdkgen.NewVersion("v2", "voicegateway/api/v2", voicev2.SDKAPI)),
	} {
		var err error
		if *check {
			err = api.Verify()
		} else {
			err = api.Generate()
		}
		if err != nil {
			return err
		}
	}
	for _, schema := range []apisdkgen.StorageSchema{
		apisdkgen.NewStorageSchema("httpserver/geoip/data/v1/schema.json", geoipv1.Storage),
		apisdkgen.NewStorageSchema("oauth/oauthserver/data/v5/schema.json", oauthv5.Storage),
		apisdkgen.NewStorageSchema("voicegateway/data/v1/schema.json", configv1.Storage),
		apisdkgen.NewStorageSchema("voicegateway/voicertc/data/v1/schema.json", activityv1.Storage),
	} {
		var err error
		if *check {
			err = schema.Verify()
		} else {
			err = schema.Generate()
		}
		if err != nil {
			return err
		}
	}
	const destination = "android/gomode/src/main/assets/voice-policy.txt"
	if *check {
		data, err := os.ReadFile(destination)
		if err != nil {
			return err
		}
		if !bytes.Equal(data, []byte(policy.Instructions)) {
			return fmt.Errorf("%s is stale; run make fix", destination)
		}
		return nil
	}
	if err := os.MkdirAll("android/gomode/src/main/assets", 0o750); err != nil {
		return err
	}
	return os.WriteFile(destination, []byte(policy.Instructions), 0o600)
}
