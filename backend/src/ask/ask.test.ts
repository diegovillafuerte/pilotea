/**
 * "Ask Kompara" model module: the answer validator (the shared cases in validator-cases.json, which
 * the Android tests also run, plus what JSON cannot express), the time budget, and the request the
 * Anthropic-backed client sends (through a stub SDK client; no network).
 */

import { describe, it, expect, vi, afterEach } from "vitest";
import { readFileSync } from "node:fs";
import Anthropic from "@anthropic-ai/sdk";
import {
  ANSWER_ALPHABET,
  ASK_BUDGET_MS,
  ASK_SYSTEM_PROMPT,
  AnthropicAskModel,
  NUMBER_WORDS,
  OUT_OF_SCOPE_ANSWER,
  answerQuestion,
  validateAskAnswer,
  type AskModel,
} from "./ask.js";

interface ValidatorCase {
  name: string;
  kind: string;
  answer: unknown;
  factIds: string[];
  /** "ok", or the reason the validator gives. */
  expect: string;
  /** For an accepted case whose returned text differs from `answer` (NFC repair, out_of_scope line). */
  returns?: string;
}

const shared = JSON.parse(readFileSync(new URL("./validator-cases.json", import.meta.url), "utf8")) as {
  numberWords: string[];
  outOfScopeAnswer: string;
  alphabet: string;
  cases: ValidatorCase[];
};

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

describe("the shared validator cases (validator-cases.json, also run by the Android tests)", () => {
  it("hold the server's word list, out-of-scope line and alphabet", () => {
    expect(shared.numberWords).toEqual(NUMBER_WORDS);
    expect(shared.outOfScopeAnswer).toBe(OUT_OF_SCOPE_ANSWER);
    expect(shared.alphabet).toBe(ANSWER_ALPHABET);
  });

  it("cover every rule, accepted and rejected", () => {
    expect([...new Set(shared.cases.map((c) => c.expect))].sort()).toEqual([
      "charset",
      "number_word",
      "ok",
      "placeholder_boundary",
      "shape",
      "ungrounded",
      "unknown_placeholder",
    ]);
  });

  it.each(shared.cases.map((c) => [c.name, c] as const))("%s", (_name, c) => {
    const result = validateAskAnswer({ kind: c.kind, answer: c.answer }, new Set(c.factIds));
    if (c.expect === "ok") {
      expect(result).toEqual({ ok: true, answer: { kind: c.kind, answer: c.returns ?? c.answer } });
    } else {
      expect(result).toEqual({ ok: false, reason: c.expect });
    }
  });
});

describe("validateAskAnswer", () => {
  it.each([
    ["two placeholders in a row", "Llevas 99 viajes.", "Llevas {hoy.viajes}{hoy.viajes} viajes.", "placeholder_boundary"],
    ["only a space between two", "Llevas 9 2 viajes.", "Llevas {hoy.viajes} {dias.dos} viajes.", "placeholder_boundary"],
    ["only a period between two", "Llevas 9.2 horas.", "Llevas {hoy.viajes}.{dias.dos} horas.", "placeholder_boundary"],
    ["punto between two", "Fueron 9 punto 2 horas.", "Fueron {hoy.viajes} punto {dias.dos} horas.", "placeholder_boundary"],
    ["a one-letter unit between two", "Trabajaste 9 h 2 min.", "Trabajaste {hoy.viajes} h {dias.dos} min.", "placeholder_boundary"],
    ["a minus sign before one", "Tu saldo es -$1,234.", "Tu saldo es -{hoy.viajes_pago}.", "charset"],
    ["a dollar sign and a space before one", "Te pagaron $ 9.", "Te pagaron $ {hoy.viajes}.", "charset"],
    ["a percent sign after one", "Aceptaste 9 % de los viajes.", "Aceptaste {hoy.viajes} % de los viajes.", "charset"],
    ["a slash between two", "Vas 9/2.", "Vas {hoy.viajes}/{dias.dos}.", "charset"],
    ["a digit after one", "Llevas 90 viajes.", "Llevas {hoy.viajes}0 viajes.", "charset"],
  ])("rejects %s (the driver would see %j)", (_case, seen, template, reason) => {
    expect(substitute(template)).toBe(seen);
    expect(check(template)).toEqual({ ok: false, reason });
  });

  it("accepts every character of the alphabet outside placeholders", () => {
    const letters = [...ANSWER_ALPHABET].filter((ch) => /\p{L}/u.test(ch)).join("");
    expect(check(`¿Llevas {hoy.viajes}? ¡Sí! (bien), "mucho"; así: ${letters}.`).ok).toBe(true);
  });

  it.each(
    Array.from({ length: 0x7f - 0x21 }, (_, i) => String.fromCharCode(0x21 + i)).filter(
      (ch) => !ANSWER_ALPHABET.includes(ch),
    ),
  )("rejects the printable ASCII character %j outside the alphabet", (ch) => {
    expect(check(`Llevas {hoy.viajes} viajes ${ch} hoy.`)).toEqual({ ok: false, reason: "charset" });
  });

  it.each([
    "\t", "\n", "\r", "\u000B", "\u000C", "\u0085", "\u00A0", "\u1680", "\u2000", "\u2007", "\u200A",
    "\u2028", "\u2029", "\u202F", "\u205F", "\u3000", "\uFEFF", "\u200B", "\u200C", "\u200D", "\u2060",
    "\u00AD", "\u061C", "\u200E", "\u200F", "\u202A", "\u202B", "\u202C", "\u202D", "\u202E", "\u2066",
    "\u2067", "\u2068", "\u2069", "\u2010", "\u2011", "\u2012", "\u2013", "\u2014", "\u2212", "\u00AB",
    "\u00BB", "\u2018", "\u2019", "\u201C", "\u201D",
  ])("rejects the space, control or punctuation %j", (ch) => {
    expect(check(`Llevas {hoy.viajes}${ch}viajes hoy.`)).toEqual({ ok: false, reason: "charset" });
  });

  it("covers the contract's words and the review's additions; un, una and quincena are allowed", () => {
    const required = [
      "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez", "once", "doce",
      "trece", "catorce", "quince", "dieciséis", "diecisiete", "dieciocho", "diecinueve", "veinte",
      "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa",
      "cien", "ciento", "cientos", "mil", "millón", "millones",
      "uno", "billón", "billones", "trillón", "trillones",
      "medio", "media", "mitad", "doble", "triple", "par", "docena", "docenas",
      "decena", "decenas", "centena", "centenas", "millar", "millares", "cuarto", "cuartos", "tercio", "tercios",
    ];
    for (const word of required) expect(NUMBER_WORDS).toContain(word);
    for (const allowed of ["un", "una", "quincena"]) expect(NUMBER_WORDS).not.toContain(allowed);
  });

  it.each(NUMBER_WORDS.flatMap((word) => [
    ["composed", word.normalize("NFC")],
    ["decomposed", word.normalize("NFD")],
    ["upper-case decomposed", word.toUpperCase().normalize("NFD")],
  ]))("rejects every listed word, %s: %j", (_form, word) => {
    expect(check(`Fueron ${word} viajes por {hoy.viajes_pago}.`)).toEqual({ ok: false, reason: "number_word" });
  });

  it("returns the NFC form it validated", () => {
    const decomposed = "Este di\u0301a llevas {hoy.viajes}.";
    const result = check(decomposed);
    expect(result).toEqual({ ok: true, answer: { kind: "answer", answer: "Este día llevas {hoy.viajes}." } });
  });

  it("has an out_of_scope line that passes the checks itself", () => {
    expect(validateAskAnswer({ kind: "missing_data", answer: OUT_OF_SCOPE_ANSWER }, new Set()).ok).toBe(true);
  });

  it.each([
    ["a missing kind", { answer: "Hola {hoy.viajes}." }],
    ["a missing answer", { kind: "answer" }],
    ["an extra key", { kind: "answer", answer: "Hola {hoy.viajes}.", note: "x" }],
    ["a non-object", "Hola."],
    ["an array", ["answer", "Hola."]],
    ["null", null],
  ])("rejects %s as a bad shape", (_case, output) => {
    expect(validateAskAnswer(output, IDS)).toEqual({ ok: false, reason: "shape" });
  });
});

describe("ASK_SYSTEM_PROMPT", () => {
  // The phone sends "hoy.ganancia" ("$762") and "hoy.viajes" ("6 viajes", its noun included): an example the model copies must
  // name ids the phone sends, pass the check, and never repeat a value's noun ("6 viajes viajes").
  it("words its examples with the phone's own ids and value shapes", () => {
    const ids = new Set([...ASK_SYSTEM_PROMPT.matchAll(/\{([^{}]*)\}/g)].map((match) => match[1]!));
    expect(ids).toEqual(new Set(["hoy.ganancia", "hoy.viajes"]));
    expect(ASK_SYSTEM_PROMPT).not.toMatch(/\{hoy\.viajes\} viajes/);
    expect(ASK_SYSTEM_PROMPT).toContain('Example: "Hoy llevas {hoy.ganancia} en {hoy.viajes}."');
    expect(validateAskAnswer({ kind: "answer", answer: "Hoy llevas {hoy.ganancia} en {hoy.viajes}." }, ids).ok).toBe(true);
    expect(ASK_SYSTEM_PROMPT).toContain('A value may already carry its noun, such as "6 viajes"; never repeat the noun after its placeholder.');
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
