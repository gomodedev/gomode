// Golden tests for generated voice gateway protocol DTO JSON.

import { describe, it } from "node:test";
import { expect } from "../tests/expect";

import {
  type ContextUpdate,
  type PeerAnswer,
  type PeerOffer,
  type PeerPlan,
  type SessionReady,
  type SessionResume,
  type SessionResumed,
  type UserMessage,
  type ReasoningDelta,
  type SessionSetup,
  type ToolResult,
  MessageKindContextUpdate,
  MessageKindPeerAnswer,
  MessageKindPeerOffer,
  MessageKindPeerPlan,
  MessageKindSessionReady,
  MessageKindSessionResume,
  MessageKindSessionResumed,
  PeerRemoteGateway,
  MessageKindReasoningDelta,
  MessageKindUserMessage,
  MessageKindSessionSetup,
  MessageKindToolResult,
} from "../../sdk/voicegateway/ts/v3/types.gen";

describe("voice gateway generated protocol DTOs", () => {
  it("serializes session setup exactly", () => {
    const msg: SessionSetup = {
      kind: MessageKindSessionSetup,
      voice: { name: "Kore", language: "en" },
      tools: [
        {
          name: "items_list",
          description: "List items",
          parameters: { type: "object", properties: {} },
        },
      ],
      context: { systemInstruction: "system prompt" },
    };

    expect(JSON.stringify(msg)).toBe(
      '{"kind":"session.setup","voice":{"name":"Kore","language":"en"},"tools":[{"name":"items_list","description":"List items","parameters":{"type":"object","properties":{}}}],"context":{"systemInstruction":"system prompt"}}',
    );
  });

  it("serializes context updates exactly", () => {
    const msg: ContextUpdate = {
      kind: MessageKindContextUpdate,
      context: { text: "status update" },
    };

    expect(JSON.stringify(msg)).toBe('{"kind":"context.update","context":{"text":"status update"}}');
  });

  it("serializes user messages exactly", () => {
    const msg: UserMessage = {
      kind: MessageKindUserMessage,
      text: "Say exactly one word: Ready",
    };

    expect(JSON.stringify(msg)).toBe('{"kind":"user.message","text":"Say exactly one word: Ready"}');
  });

  it("serializes tool results exactly", () => {
    const msg: ToolResult = {
      kind: MessageKindToolResult,
      id: "call-1",
      name: "tasks_list",
      result: { ok: true },
    };

    expect(JSON.stringify(msg)).toBe('{"kind":"tool.result","id":"call-1","name":"tasks_list","result":{"ok":true}}');
  });

  it("serializes reasoning deltas exactly", () => {
    const msg: ReasoningDelta = {
      kind: MessageKindReasoningDelta,
      text: "Compare the two dates. ",
    };

    expect(JSON.stringify(msg)).toBe('{"kind":"reasoning.delta","text":"Compare the two dates. "}');
  });

  it("parses and serializes control WebSocket media negotiation exactly", () => {
    const plan: PeerPlan = {
      kind: MessageKindPeerPlan,
      id: "plan-1",
      remote: PeerRemoteGateway,
      iceServers: [{ urls: ["stun:stun.example:3478"] }],
    };
    const offer: PeerOffer = { kind: MessageKindPeerOffer, planID: "plan-1", sdp: "v=0" };
    const answer: PeerAnswer = { kind: MessageKindPeerAnswer, planID: "plan-1", sdp: "v=0" };

    expect(JSON.stringify(plan)).toBe(
      '{"kind":"peer.plan","id":"plan-1","remote":"gateway","iceServers":[{"urls":["stun:stun.example:3478"]}]}',
    );
    expect(JSON.stringify(offer)).toBe('{"kind":"peer.offer","planID":"plan-1","sdp":"v=0"}');
    expect(JSON.stringify(answer)).toBe('{"kind":"peer.answer","planID":"plan-1","sdp":"v=0"}');
  });

  it("parses and serializes control WebSocket resume exactly", () => {
    const ready: SessionReady = { kind: MessageKindSessionReady, resumeToken: "token-1" };
    const resume: SessionResume = { kind: MessageKindSessionResume, resumeToken: "token-1", received: 7 };
    const resumed: SessionResumed = { kind: MessageKindSessionResumed, resumeToken: "token-2", received: 3 };

    expect(JSON.stringify(ready)).toBe('{"kind":"session.ready","resumeToken":"token-1"}');
    expect(JSON.stringify(resume)).toBe('{"kind":"session.resume","resumeToken":"token-1","received":7}');
    expect(JSON.stringify(resumed)).toBe('{"kind":"session.resumed","resumeToken":"token-2","received":3}');
  });
});
