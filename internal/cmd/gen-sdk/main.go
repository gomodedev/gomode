// gen-sdk CLI: TypeScript, Kotlin, Swift SDK generation, API.md reference, data/vN schema.json

// Command gen-sdk generates versioned Go Mode protocol SDK packages.
//
// It writes TypeScript, Kotlin, and Swift clients and an API.<version>.md reference under
// sdk/<family> for discovery and SKILL.md frontmatter (gomode v1), MCP (v1), OAuth (v1), and the
// voice gateway (v2 and v3). Imports name their version: TypeScript exports
// @gomodedev/gomode/sdk/<family>/<version>/*, Kotlin packages end in .sdk.v1, .sdk.v2 or .sdk.v3,
// and Swift library products are GoModeSDKV1, MCPSDKV1, OAuthSDKV1, VoiceGatewaySDKV2, and
// VoiceGatewaySDKV3.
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
	geoipv2 "github.com/gomodedev/gomode/httpserver/geoip/data/v2"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/oauth"
	oauthv6 "github.com/gomodedev/gomode/oauth/oauthserver/data/v6"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	configv2 "github.com/gomodedev/gomode/voicegateway/data/v2"
	"github.com/gomodedev/gomode/voicegateway/policy"
	activityv2 "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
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
	apis := []apisdkgen.API{
		apisdkgen.NewAPI("sdk/gomode", "GoModeSDK",
			apisdkgen.NewVersion("v1", ".", gomode.SDKAPI)),
		apisdkgen.NewAPI("sdk/mcp", "MCPSDK",
			apisdkgen.NewVersion("v1", "mcp", mcp.SDKAPI)),
		apisdkgen.NewAPI("sdk/oauth", "OAuthSDK",
			apisdkgen.NewVersion("v1", "oauth", oauth.SDKAPI)),
		apisdkgen.NewAPI("sdk/voicegateway", "VoiceGatewaySDK",
			// TODO(2026-12-22): drop v2 with voiceapi.ProtocolV2; see its removal condition.
			apisdkgen.NewVersion("v2", "voicegateway/api/v2", voicev2.SDKAPI),
			apisdkgen.NewVersion("v3", "voicegateway/api/v3", voicev3.SDKAPI)),
	}
	schemas := []apisdkgen.StorageSchema{
		apisdkgen.NewStorageSchema("httpserver/geoip/data/v2/schema.json", geoipv2.Storage),
		apisdkgen.NewStorageSchema("oauth/oauthserver/data/v6/schema.json", oauthv6.Storage),
		apisdkgen.NewStorageSchema("voicegateway/data/v2/schema.json", configv2.Storage),
		apisdkgen.NewStorageSchema("voicegateway/voicertc/data/v2/schema.json", activityv2.Storage),
	}
	const destination = "android/gomode/src/main/assets/voice-policy.txt"
	if *check {
		if err := apisdkgen.Verify(apis, schemas); err != nil {
			return err
		}
		data, err := os.ReadFile(destination)
		if err != nil {
			return err
		}
		if !bytes.Equal(data, []byte(policy.Instructions)) {
			return fmt.Errorf("%s is stale; run make fix", destination)
		}
		return nil
	}
	if err := apisdkgen.Generate(apis, schemas); err != nil {
		return err
	}
	if err := os.MkdirAll("android/gomode/src/main/assets", 0o750); err != nil {
		return err
	}
	return os.WriteFile(destination, []byte(policy.Instructions), 0o600)
}
