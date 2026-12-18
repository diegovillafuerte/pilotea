/**
 * The Claude Vision client's SDK options: statement content must not reach the logs or traces,
 * whatever ANTHROPIC_LOG or an OpenTelemetry setup says (SDK 1.x logs request and response bodies at
 * "debug" and can put content in spans). No request is made.
 */

import { describe, it, expect, vi, afterEach } from "vitest";
import type Anthropic from "@anthropic-ai/sdk";
import { AnthropicVisionClient } from "./claude.js";

afterEach(() => {
  vi.unstubAllEnvs();
});

describe("AnthropicVisionClient", () => {
  it("builds its SDK client with logging capped at warn and tracing off, even with ANTHROPIC_LOG=debug", () => {
    vi.stubEnv("ANTHROPIC_LOG", "debug");
    vi.stubEnv("ANTHROPIC_API_KEY", "test-key");
    const sdk = (new AnthropicVisionClient() as unknown as { getClient(): Anthropic }).getClient();
    expect(sdk.logLevel).toBe("warn");
    expect(sdk.openTelemetry.traces.enabled).toBe(false);
  });
});
