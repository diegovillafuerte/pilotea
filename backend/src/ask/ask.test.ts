/**
 * "Ask Kompara" model module: the answer validator on its own, and the request the Anthropic-backed
 * client sends (through a stub SDK client; no network).
 */

import { describe, it, expect } from "vitest";
import Anthropic from "@anthropic-ai/sdk";
import {
  ASK_SYSTEM_PROMPT,
  AnthropicAskModel,
  MAX_ANSWER_CHARS,
  NUMBER_WORDS,
  validateAskAnswer,
} from "./ask.js";

const IDS = new Set(["hoy.viajes", "hoy.viajes_pago", "semana.mejor_dia", "dias.dos"]);
const check = (answer: unknown, kind: unknown = "answer") => validateAskAnswer({ kind, answer }, IDS);

describe("validateAskAnswer", () => {
  it("accepts a template whose figures are all placeholders of this request", () => {
    const result = check("Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes.");
    expect(result).toEqual({
      ok: true,
      answer: { kind: "answer", answer: "Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes." },
    });
  });

  it("accepts each kind, and an answer with no placeholder", () => {
    expect(check("Aún no tengo viajes de esta semana.", "missing_data").ok).toBe(true);
    expect(check("Puedo contarte de tus viajes, ganancias y horas.", "out_of_scope").ok).toBe(true);
  });

  it("allows un, una and uno, which are articles", () => {
    expect(check("Con un viaje más y una hora menos, uno ve {hoy.viajes}.").ok).toBe(true);
  });

  it("allows digits and number words inside a placeholder", () => {
    expect(check("Tu mejor día fue {semana.mejor_dia} y {dias.dos}.").ok).toBe(true);
  });

  it("allows words that merely contain a number word", () => {
    expect(check("Esa dosis de trabajo rindió {hoy.viajes_pago}; tus tresillos, también.").ok).toBe(true);
  });

  it.each([
    ["an id not in this request", "Llevas {hoy.km}."],
    ["an id that differs only in case", "Llevas {Hoy.viajes}."],
    ["spaces inside the braces", "Llevas { hoy.viajes }."],
    ["empty braces", "Llevas {} viajes."],
    ["an unclosed brace", "Llevas {hoy.viajes viajes."],
    ["a stray closing brace", "Llevas hoy.viajes} viajes."],
    ["nested braces", "Llevas {{hoy.viajes}}."],
  ])("rejects %s", (_case, answer) => {
    expect(check(answer)).toEqual({ ok: false, reason: "unknown_placeholder" });
  });

  it.each([
    ["an ASCII digit", "Llevas 5 viajes."],
    ["a digit glued to a placeholder", "Llevas {hoy.viajes}0 viajes."],
    ["a full-width digit", "Llevas ５ viajes."],
    ["a fraction", "Llevas ½ hora."],
    ["a superscript", "Llevas {hoy.viajes} km²."],
  ])("rejects %s outside a placeholder", (_case, answer) => {
    expect(check(answer)).toEqual({ ok: false, reason: "digit" });
  });

  it.each([
    "Llevas cinco viajes.",
    "Llevas Veinte viajes.",
    "Fueron dieciseis horas.",
    "Fueron dieciséis horas.",
    "Ganaste un millón.",
    "Ganaste millones.",
    "Van cientos de kilómetros.",
    "Ganaste quinientas.",
    "Llevas veintitrés viajes.",
    "Llevas cero viajes.",
    "Ganaste mil.",
    "Ganaste MIL.",
  ])("rejects a number word: %s", (answer) => {
    expect(check(answer)).toEqual({ ok: false, reason: "number_word" });
  });

  it("covers the contract's words: dos to veinte, the tens, cien, ciento(s), mil, millón and millones", () => {
    const required = [
      "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez", "once", "doce",
      "trece", "catorce", "quince", "dieciséis", "diecisiete", "dieciocho", "diecinueve", "veinte",
      "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa",
      "cien", "ciento", "cientos", "mil", "millón", "millones",
    ];
    for (const word of required) expect(NUMBER_WORDS).toContain(word);
    for (const article of ["un", "una", "uno"]) expect(NUMBER_WORDS).not.toContain(article);
    for (const word of NUMBER_WORDS) {
      expect({ word, result: check(`Fueron ${word} viajes.`) }).toEqual({
        word,
        result: { ok: false, reason: "number_word" },
      });
    }
  });

  it.each([
    ["an unknown kind", { kind: "advice", answer: "Hola." }],
    ["a missing kind", { answer: "Hola." }],
    ["an empty answer", { kind: "answer", answer: "" }],
    ["an answer over the limit", { kind: "answer", answer: "a".repeat(MAX_ANSWER_CHARS + 1) }],
    ["an answer that is not a string", { kind: "answer", answer: 5 }],
    ["an extra key", { kind: "answer", answer: "Hola.", note: "x" }],
    ["a non-object", "Hola."],
    ["null", null],
  ])("rejects %s as a bad shape", (_case, output) => {
    expect(validateAskAnswer(output, IDS)).toEqual({ ok: false, reason: "shape" });
  });

  it("accepts an answer of exactly the limit", () => {
    expect(check("a".repeat(MAX_ANSWER_CHARS)).ok).toBe(true);
  });
});

describe("AnthropicAskModel", () => {
  function stubClient(response: unknown) {
    const calls: unknown[] = [];
    const client = {
      beta: {
        messages: {
          create: async (params: unknown) => {
            calls.push(params);
            return response;
          },
        },
      },
    } as unknown as Anthropic;
    return { client, calls };
  }

  const usage = {
    input_tokens: 1200,
    output_tokens: 90,
    cache_read_input_tokens: 800,
    cache_creation_input_tokens: 0,
    output_tokens_details: { thinking_tokens: 40 },
    iterations: null,
  };

  it("sends one low-effort, structured-output request with the default refusal fallback", async () => {
    const { client, calls } = stubClient({
      model: "claude-opus-5-5",
      stop_reason: "end_turn",
      stop_details: null,
      content: [
        { type: "thinking", thinking: "", signature: "sig" },
        { type: "text", text: '{"kind":"answer","answer":"Llevas {hoy.viajes}."}' },
      ],
      usage,
    });
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete({
      system: ASK_SYSTEM_PROMPT,
      user: "the user message",
    });

    expect(calls).toHaveLength(1);
    const params = calls[0] as Record<string, unknown>;
    expect(params).toMatchObject({
      model: "claude-opus-5-5",
      max_tokens: 4096,
      betas: ["server-side-fallback-2026-07-01"],
      fallbacks: "default",
      system: [{ type: "text", text: ASK_SYSTEM_PROMPT, cache_control: { type: "ephemeral" } }],
      messages: [{ role: "user", content: "the user message" }],
    });
    const outputConfig = params.output_config as { effort: string; format: { type: string; schema: unknown } };
    expect(outputConfig.effort).toBe("low");
    expect(outputConfig.format.type).toBe("json_schema");
    // What goes over the wire (the helper's parse function is not serialized).
    expect(JSON.parse(JSON.stringify(outputConfig.format.schema))).toEqual({
      type: "object",
      properties: {
        kind: { enum: ["answer", "missing_data", "out_of_scope"] },
        answer: { type: "string", description: "{minLength: 1, maxLength: 500}" },
      },
      additionalProperties: false,
      required: ["kind", "answer"],
    });
    for (const absent of ["thinking", "tools", "tool_choice", "temperature", "top_p", "top_k", "stream"]) {
      expect(params).not.toHaveProperty(absent);
    }

    expect(reply).toEqual({
      stopReason: "end_turn",
      refusalCategory: null,
      text: '{"kind":"answer","answer":"Llevas {hoy.viajes}."}',
      model: "claude-opus-5-5",
      fallback: false,
      usage: {
        inputTokens: 1200,
        outputTokens: 90,
        cacheReadInputTokens: 800,
        cacheCreationInputTokens: 0,
        thinkingTokens: 40,
      },
    });
  });

  it("reads the text after a fallback block and reports the fallback that served it", async () => {
    const { client } = stubClient({
      model: "claude-opus-4-8",
      stop_reason: "end_turn",
      stop_details: null,
      content: [
        { type: "fallback", from: { model: "claude-opus-5-5" }, to: { model: "claude-opus-4-8" } },
        { type: "text", text: '{"kind":"out_of_scope","answer":"Solo te cuento de tu trabajo."}' },
      ],
      usage: { ...usage, iterations: [{ type: "message" }, { type: "fallback_message" }] },
    });
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete({ system: "s", user: "u" });
    expect(reply.text).toBe('{"kind":"out_of_scope","answer":"Solo te cuento de tu trabajo."}');
    expect(reply.model).toBe("claude-opus-4-8");
    expect(reply.fallback).toBe(true);
  });

  it("passes a refusal through with its category and no text", async () => {
    const { client } = stubClient({
      model: "claude-opus-5-5",
      stop_reason: "refusal",
      stop_details: { type: "refusal", category: "cyber", explanation: null },
      content: [],
      usage,
    });
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete({ system: "s", user: "u" });
    expect(reply).toMatchObject({ stopReason: "refusal", refusalCategory: "cyber", text: "" });
  });
});
