// Adapts the v2 session contract at the RTC and text transport boundaries, and v2's data channel diagnostics.

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicertc

import (
	"encoding/json/v2"
	"net"
	"strconv"
	"strings"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// clientProtocolMessage returns data, a client message in wire version v, as
// v3. A v2 session.setup passes through the v2 schema, which strips each
// tool's readOnly and async, so a v2 client's tools always run as sync.
func clientProtocolMessage(v voiceapi.ProtocolVersion, data []byte) ([]byte, error) {
	if v != voiceapi.ProtocolV2 {
		return data, nil
	}
	var env voicev2.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	if env.Kind != voicev2.MessageKindSessionSetup {
		return data, nil
	}
	var setup voicev2.SessionSetup
	if err := json.Unmarshal(data, &setup); err != nil {
		return nil, err
	}
	return json.Marshal(&setup)
}

// serverProtocolMessage returns data, a v3 gateway message, in wire version v.
// v2 reports a cancelled tool call as an interruption by the tool, and every
// other interruption as one by the user.
func serverProtocolMessage(v voiceapi.ProtocolVersion, data []byte) ([]byte, error) {
	if v != voiceapi.ProtocolV2 {
		return data, nil
	}
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	switch env.Kind {
	case voicev3.MessageKindToolCancel:
		return json.Marshal(&voicev2.Interrupted{Kind: voicev2.MessageKindInterrupted, Source: voicev2.InterruptSourceTool, Message: "tool call cancelled"})
	case voicev3.MessageKindInterrupted:
		var msg voicev3.Interrupted
		if err := json.Unmarshal(data, &msg); err != nil {
			return nil, err
		}
		return json.Marshal(&voicev2.Interrupted{Kind: voicev2.MessageKindInterrupted, Source: voicev2.InterruptSourceUser, Message: msg.Message})
	default:
		return data, nil
	}
}

func buildVoiceRTCDiagnostics(sessionID string, server *voicev2.VoiceRTCServerDiagnostics, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
	if client == nil {
		client = &voicev2.VoiceRTCClientDiagnostics{}
	}
	issue, side, message := classifyVoiceRTCConnectivity(server, client)
	return voicev2.VoiceRTCDiagnosticsResp{
		SessionID: sessionID,
		Issue:     issue,
		Side:      side,
		Message:   message,
		Server:    *server,
		Client:    *client,
	}
}

func voiceRTCUDPEndpoints(candidates []udpCandidate) []voicev2.VoiceRTCUDPEndpoint {
	if len(candidates) == 0 {
		return nil
	}
	endpoints := make([]voicev2.VoiceRTCUDPEndpoint, 0, len(candidates))
	for _, c := range candidates {
		endpoints = append(endpoints, voicev2.VoiceRTCUDPEndpoint{Host: c.host.String(), Port: c.port})
	}
	return endpoints
}

func formatUDPServerCandidates(server *voicev2.VoiceRTCServerDiagnostics) string {
	if len(server.UDPEndpoints) == 0 {
		return "unknown"
	}
	candidates := make([]string, 0, len(server.UDPEndpoints))
	for _, e := range server.UDPEndpoints {
		candidates = append(candidates, net.JoinHostPort(e.Host, strconv.Itoa(e.Port)))
	}
	return strings.Join(candidates, ", ")
}

func classifyVoiceRTCConnectivity(server *voicev2.VoiceRTCServerDiagnostics, client *voicev2.VoiceRTCClientDiagnostics) (voicev2.VoiceRTCConnectivityIssue, voicev2.VoiceRTCConnectivitySide, string) {
	if !server.SessionFound {
		return voicev2.VoiceRTCConnectivityIssueServerSessionMissing,
			voicev2.VoiceRTCConnectivitySideServer,
			"session missing"
	}
	serverICE := strings.ToLower(string(server.ICEConnectionState))
	clientICE := strings.ToLower(string(client.ICEConnectionState))
	clientConn := strings.ToLower(string(client.ConnectionState))
	if serverICE == "failed" || serverICE == "disconnected" || serverICE == "closed" {
		return voicev2.VoiceRTCConnectivityIssueServerICEFailed,
			voicev2.VoiceRTCConnectivitySideNetwork,
			"server ICE failed; UDP is not flowing"
	}
	if !server.DataChannelOpened {
		if clientICE == "failed" || clientICE == "disconnected" || clientICE == "closed" || clientConn == "failed" || clientConn == "closed" {
			return voicev2.VoiceRTCConnectivityIssueUDPUnreachable,
				voicev2.VoiceRTCConnectivitySideNetwork,
				"no ICE with UDP candidates " + formatUDPServerCandidates(server)
		}
		if clientICE == "connected" || clientICE == "completed" || clientConn == "connected" {
			return voicev2.VoiceRTCConnectivityIssueDataChannelNotOpen,
				voicev2.VoiceRTCConnectivitySideClient,
				"ICE connected, data channel closed"
		}
		return voicev2.VoiceRTCConnectivityIssueUDPUnreachable,
			voicev2.VoiceRTCConnectivitySideNetwork,
			"no data channel on UDP candidates " + formatUDPServerCandidates(server)
	}
	if !server.BackendConnected {
		return voicev2.VoiceRTCConnectivityIssueVoiceBackendConnecting,
			voicev2.VoiceRTCConnectivitySideServer,
			"backend not connected"
	}
	if !server.SessionReadySent {
		return voicev2.VoiceRTCConnectivityIssueVoiceBackendConnecting,
			voicev2.VoiceRTCConnectivitySideServer,
			"backend connected, no session.ready"
	}
	return voicev2.VoiceRTCConnectivityIssueSessionReadyNotDelivered,
		voicev2.VoiceRTCConnectivitySideClient,
		"session.ready not received"
}
