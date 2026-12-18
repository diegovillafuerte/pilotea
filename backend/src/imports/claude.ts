/**
 * Claude Vision client for the import pipeline.
 *
 * Ported verbatim from the legacy web app (src/lib/claude/client.ts) — the
 * request shape (document block for PDFs, image block for screenshots, single
 * user turn with the prompt text last) is production-proven against real Uber /
 * DiDi / InDrive exports. The client is injectable (`VisionClient`) so tests can
 * replay fixture JSON without an ANTHROPIC_API_KEY or any network call.
 *
 * Model note: the model id is the production-proven value from the web app,
 * overridable via CLAUDE_VISION_MODEL. The bare `new Anthropic()` constructor
 * (SDK 1.x, API version 2026-10-21) reads ANTHROPIC_API_KEY from the environment.
 */

import Anthropic from "@anthropic-ai/sdk";

// ─── Types ────────────────────────────────────────────────────
export interface VisionInput {
  data: string; // base64-encoded file content
  mediaType: "image/jpeg" | "image/png" | "image/webp" | "image/gif" | "application/pdf";
}

export interface VisionRequest {
  systemPrompt: string;
  inputs: VisionInput[];
  userPrompt: string;
  maxTokens?: number;
}

export interface VisionResponse {
  text: string;
  usage: {
    input_tokens: number;
    output_tokens: number;
  };
}

/**
 * Minimal Claude Vision surface the parsers depend on. Tests inject a fake that
 * replays fixture JSON; production uses {@link AnthropicVisionClient}.
 */
export interface VisionClient {
  callClaudeVision(request: VisionRequest): Promise<VisionResponse>;
}

// ─── Constants ────────────────────────────────────────────────
// Production-proven model from the web MVP. Overridable via env for migration.
const DEFAULT_MODEL = process.env.CLAUDE_VISION_MODEL ?? "claude-sonnet-4-20250514";
const DEFAULT_MAX_TOKENS = 2000;

// ─── Anthropic-backed client ──────────────────────────────────
export class AnthropicVisionClient implements VisionClient {
  private client: Anthropic | null = null;

  private getClient(): Anthropic {
    if (!this.client) {
      // Reads ANTHROPIC_API_KEY from the environment. SDK 1.x logs request and response bodies at
      // "debug" (ANTHROPIC_LOG) and can put content in OpenTelemetry spans: statements stay out of
      // both.
      this.client = new Anthropic({ logLevel: "warn", openTelemetry: false });
    }
    return this.client;
  }

  /**
   * Send files (images or PDFs) to Claude Vision and get a text response.
   * Reusable by all parsers (Uber PDF, Uber screenshot, DiDi, InDrive).
   */
  async callClaudeVision(request: VisionRequest): Promise<VisionResponse> {
    const client = this.getClient();

    const contentBlocks: Anthropic.Messages.ContentBlockParam[] = [];

    for (const input of request.inputs) {
      if (input.mediaType === "application/pdf") {
        contentBlocks.push({
          type: "document",
          source: {
            type: "base64",
            media_type: "application/pdf",
            data: input.data,
          },
        });
      } else {
        contentBlocks.push({
          type: "image",
          source: {
            type: "base64",
            media_type: input.mediaType,
            data: input.data,
          },
        });
      }
    }

    contentBlocks.push({
      type: "text",
      text: request.userPrompt,
    });

    const response = await client.messages.create({
      model: DEFAULT_MODEL,
      max_tokens: request.maxTokens ?? DEFAULT_MAX_TOKENS,
      system: request.systemPrompt,
      messages: [
        {
          role: "user",
          content: contentBlocks,
        },
      ],
    });

    const textBlock = response.content.find((block) => block.type === "text");
    if (!textBlock || textBlock.type !== "text") {
      throw new Error("Claude Vision did not return a text response");
    }

    return {
      text: textBlock.text,
      usage: {
        input_tokens: response.usage.input_tokens,
        output_tokens: response.usage.output_tokens,
      },
    };
  }
}

/**
 * Parse a JSON response from Claude, handling markdown code fences.
 * Claude sometimes wraps JSON in ```json ... ``` blocks.
 *
 * Ported verbatim from the web app.
 */
export function extractJsonFromResponse(text: string): unknown {
  let cleaned = text.trim();

  // Strip markdown code fences if present
  const fenceMatch = cleaned.match(/^```(?:json)?\s*\n?([\s\S]*?)\n?\s*```$/);
  if (fenceMatch && fenceMatch[1] !== undefined) {
    cleaned = fenceMatch[1].trim();
  }

  try {
    return JSON.parse(cleaned);
  } catch {
    throw new Error(
      `No se pudo interpretar la respuesta de Claude como JSON. Respuesta: ${cleaned.substring(0, 200)}...`,
    );
  }
}
