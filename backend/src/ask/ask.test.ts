/**
 * "Ask Kompara" model module: the answer validator on its own, the time budget, and the request the
 * Anthropic-backed client sends (through a stub SDK client; no network).
 */

import { describe, it, expect, vi, afterEach } from "vitest";
import Anthropic from "@anthropic-ai/sdk";
import {
  ASK_BUDGET_MS,
  ASK_SYSTEM_PROMPT,
  AnthropicAskModel,
  MAX_ANSWER_CHARS,
  NUMBER_WORDS,
  OUT_OF_SCOPE_ANSWER,
  answerQuestion,
  validateAskAnswer,
  type AskModel,
} from "./ask.js";

/** The facts the templates below cite, with the values the phone would put in. */
const FACTS: Record<string, string> = {
  "hoy.viajes": "9",
  "hoy.viajes_pago": "$1,234",
  "semana.mejor_dia": "martes",
  "dias.dos": "2",
};
const IDS = new Set(Object.keys(FACTS));
const check = (answer: unknown, kind: unknown = "answer") => validateAskAnswer({ kind, answer }, IDS);
/** What the driver would see: the phone's substitution of each placeholder by its value. */
const substitute = (template: string) => template.replace(/\{([^{}]*)\}/g, (_, id: string) => FACTS[id]!);

afterEach(() => {
  vi.restoreAllMocks();
});

describe("validateAskAnswer", () => {
  it("accepts a template whose figures are all placeholders of this request", () => {
    const result = check("Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes.");
    expect(result).toEqual({
      ok: true,
      answer: { kind: "answer", answer: "Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes." },
    });
  });

  it("keeps a missing_data reply's own text, which needs no placeholder", () => {
    expect(check("Aún no tengo viajes de esta semana.", "missing_data")).toEqual({
      ok: true,
      answer: { kind: "missing_data", answer: "Aún no tengo viajes de esta semana." },
    });
  });

  it("allows un and una, which are articles", () => {
    expect(check("Con un viaje más y una hora menos llevas {hoy.viajes}.").ok).toBe(true);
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

  describe("placeholder boundaries", () => {
    it.each([
      ["two placeholders in a row", "Llevas 99 viajes.", "Llevas {hoy.viajes}{hoy.viajes} viajes."],
      ["only a space between two", "Llevas 9 2 viajes.", "Llevas {hoy.viajes} {dias.dos} viajes."],
      ["only a comma between two", "Llevas 9, 2 viajes.", "Llevas {hoy.viajes}, {dias.dos} viajes."],
      ["only a period between two", "Llevas 9.2 horas.", "Llevas {hoy.viajes}.{dias.dos} horas."],
      ["only a slash between two", "Vas 9/2.", "Vas {hoy.viajes}/{dias.dos}."],
      ["a minus sign before one", "Tu saldo es -$1,234.", "Tu saldo es -{hoy.viajes_pago}."],
      ["a dollar sign before one", "Te pagaron $9.", "Te pagaron ${hoy.viajes}."],
      ["a percent sign after one", "Aceptaste 9% de los viajes.", "Aceptaste {hoy.viajes}% de los viajes."],
      ["a digit after one", "Llevas 90 viajes.", "Llevas {hoy.viajes}0 viajes."],
      ["a letter before one", "Llevas x9 viajes.", "Llevas x{hoy.viajes} viajes."],
      ["a letter after one", "Llevas 9k viajes.", "Llevas {hoy.viajes}k viajes."],
      ["a period before one", "Llevas .9 viajes.", "Llevas .{hoy.viajes} viajes."],
    ])("rejects %s (the driver would see %j)", (_case, seen, template) => {
      expect(substitute(template)).toBe(seen);
      expect(check(template)).toEqual({ ok: false, reason: "placeholder_boundary" });
    });

    it.each([
      "{hoy.viajes} viajes llevas hoy.",
      "Llevas {hoy.viajes}",
      "Llevas {hoy.viajes} y {dias.dos}.",
      "Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes.",
      "Tu mejor día fue el {semana.mejor_dia}, con {hoy.viajes_pago}.",
      "¿Sabías que llevas {hoy.viajes}?",
      "¡Llevas {hoy.viajes}!",
      "Llevas {hoy.viajes_pago} (en {hoy.viajes} viajes).",
      "Tu día, «{semana.mejor_dia}», rindió {hoy.viajes_pago}; bien.",
      'Tu día fue "{semana.mejor_dia}": rindió {hoy.viajes_pago}.',
      "Llevas\n{hoy.viajes}\tviajes.",
    ])("accepts %j", (template) => {
      expect(check(template).ok).toBe(true);
    });
  });

  it.each([
    ["an ASCII digit", "Llevas 5 viajes y {hoy.viajes_pago}."],
    ["a full-width digit", "Llevas ５ viajes y {hoy.viajes_pago}."],
    ["a fraction", "Llevas ½ hora y {hoy.viajes_pago}."],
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
    "Llevas uno.",
    "Llevas media hora.",
    "Ganaste el doble.",
    "Llevas un par de viajes.",
    "Llevas una docena.",
    "Ganaste un billón.",
    "Fueron trillones.",
    "Fueron di­ez viajes.", // a soft hyphen inside the word
    "Fueron di​ez viajes.", // a zero-width space inside the word
  ])("rejects a number word: %j", (answer) => {
    expect(check(answer)).toEqual({ ok: false, reason: "number_word" });
  });

  it("covers the contract's words, uno, the large cardinals and the quantity words; un and una are allowed", () => {
    const required = [
      "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez", "once", "doce",
      "trece", "catorce", "quince", "dieciséis", "diecisiete", "dieciocho", "diecinueve", "veinte",
      "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa",
      "cien", "ciento", "cientos", "mil", "millón", "millones",
      "uno", "billón", "billones", "trillón", "trillones",
      "medio", "media", "mitad", "doble", "triple", "par", "docena", "docenas",
    ];
    for (const word of required) expect(NUMBER_WORDS).toContain(word);
    for (const article of ["un", "una"]) expect(NUMBER_WORDS).not.toContain(article);
  });

  it.each(NUMBER_WORDS.flatMap((word) => [
    ["composed", word.normalize("NFC")],
    ["decomposed", word.normalize("NFD")],
    ["upper-case decomposed", word.toUpperCase().normalize("NFD")],
  ]))("rejects every listed word, %s: %j", (_form, word) => {
    expect(check(`Fueron ${word} viajes.`)).toEqual({ ok: false, reason: "number_word" });
  });

  it("rejects an answer that cites no fact", () => {
    expect(check("Vas muy bien hoy, sigue así.")).toEqual({ ok: false, reason: "ungrounded" });
  });

  it("replaces an out_of_scope reply's text with the server's line, whatever the text", () => {
    for (const text of ["Claro, te cuento un chiste.", "Llevas 5 {x.y} viajes", "ok"]) {
      expect(check(text, "out_of_scope")).toEqual({
        ok: true,
        answer: { kind: "out_of_scope", answer: OUT_OF_SCOPE_ANSWER },
      });
    }
  });

  it("has an out_of_scope line that passes the checks itself", () => {
    expect(OUT_OF_SCOPE_ANSWER).toBe(
      "Puedo contestarte sobre tus viajes, tus ganancias, tus horas y tus costos, como los registra Kompara.",
    );
    expect(validateAskAnswer({ kind: "missing_data", answer: OUT_OF_SCOPE_ANSWER }, new Set()).ok).toBe(true);
  });

  it.each([
    ["an unknown kind", { kind: "advice", answer: "Hola." }],
    ["a missing kind", { answer: "Hola." }],
    ["an empty answer", { kind: "answer", answer: "" }],
    ["an answer over the limit", { kind: "answer", answer: `{hoy.viajes} ${"a".repeat(MAX_ANSWER_CHARS)}` }],
    ["an answer that is not a string", { kind: "answer", answer: 5 }],
    ["an out_of_scope answer that is not a string", { kind: "out_of_scope", answer: 5 }],
    ["an extra key", { kind: "answer", answer: "Hola {hoy.viajes}.", note: "x" }],
    ["a non-object", "Hola."],
    ["null", null],
  ])("rejects %s as a bad shape", (_case, output) => {
    expect(validateAskAnswer(output, IDS)).toEqual({ ok: false, reason: "shape" });
  });

  it("accepts an answer of exactly the limit", () => {
    const answer = `{hoy.viajes} ${"a".repeat(MAX_ANSWER_CHARS - "{hoy.viajes} ".length)}`;
    expect(answer).toHaveLength(MAX_ANSWER_CHARS);
    expect(check(answer).ok).toBe(true);
  });
});

describe("answerQuestion's time budget", () => {
  const input = { question: "¿Cómo voy?", facts: [{ id: "hoy.viajes", label: "Hoy: viajes", value: "9" }], missing: [] };

  it("is 20 seconds", () => {
    expect(ASK_BUDGET_MS).toBe(20_000);
  });

  it("gives up on a model that never answers, as a 503 outcome logged as a timeout", async () => {
    const errors = vi.spyOn(console, "error").mockImplementation(() => {});
    let signal: AbortSignal | undefined;
    const hung: AskModel = {
      complete: (_prompt, s) => {
        signal = s;
        return new Promise(() => {});
      },
    };
    const started = Date.now();
    expect(await answerQuestion(hung, input, 50)).toBeNull();
    expect(Date.now() - started).toBeLessThan(2_000);
    expect(signal?.aborted).toBe(true); // the SDK call is told to stop too
    expect(errors.mock.calls.map((args) => JSON.parse(String(args[0])))).toEqual([
      { event: "ask", outcome: "timeout", budgetMs: 50 },
    ]);
  });
});

describe("AnthropicAskModel", () => {
  function stubClient(response: unknown) {
    const calls: { params: unknown; options: unknown }[] = [];
    const client = {
      beta: {
        messages: {
          create: async (params: unknown, options: unknown) => {
            calls.push({ params, options });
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
  const signal = new AbortController().signal;

  it("sends one low-effort, structured-output request with the default refusal fallback and the budget's signal", async () => {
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
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete(
      { system: ASK_SYSTEM_PROMPT, user: "the user message" },
      signal,
    );

    expect(calls).toHaveLength(1);
    expect(calls[0]!.options).toEqual({ signal });
    const params = calls[0]!.params as Record<string, unknown>;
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
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete({ system: "s", user: "u" }, signal);
    expect(reply.text).toBe('{"kind":"out_of_scope","answer":"Solo te cuento de tu trabajo."}');
    expect(reply.model).toBe("claude-opus-4-8");
    expect(reply.fallback).toBe(true);
  });

  it.each([
    ["refusal", { type: "refusal", category: "cyber", explanation: null }, "cyber"],
    ["max_tokens", null, null],
  ])("does not read the content of a %s stop", async (stopReason, stopDetails, category) => {
    const { client } = stubClient({
      model: "claude-opus-5-5",
      stop_reason: stopReason,
      stop_details: stopDetails,
      usage,
      get content(): never {
        throw new Error("content was read");
      },
    });
    const reply = await new AnthropicAskModel("claude-opus-5-5", client).complete({ system: "s", user: "u" }, signal);
    expect(reply).toMatchObject({ stopReason, refusalCategory: category, text: "" });
  });

  it("builds its SDK client with logging capped at warn and tracing off, even with ANTHROPIC_LOG=debug", () => {
    vi.stubEnv("ANTHROPIC_LOG", "debug");
    vi.stubEnv("ANTHROPIC_API_KEY", "test-key");
    try {
      const sdk = (new AnthropicAskModel("claude-opus-5-5") as unknown as { getClient(): Anthropic }).getClient();
      expect(sdk.logLevel).toBe("warn");
      expect(sdk.openTelemetry.traces.enabled).toBe(false);
    } finally {
      vi.unstubAllEnvs();
    }
  });
});
