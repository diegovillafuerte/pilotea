/**
 * POST /v1/ask tests — pglite database, fake model client, no network.
 *
 * Covers: the flag (404 when off), start-up settings, device auth (401), every body bound (400),
 * the happy path (the model's template returned untouched), every 503 the model can cause, the
 * per-device cap (429), its Mexico City day and the midnight prune, the global cap, concurrency
 * against both caps, the server's own out_of_scope line, and that nothing of a request's body
 * reaches the logs or the database, also through createApp and the real SDK client on a stubbed
 * transport.
 */

import { describe, it, expect, beforeEach, afterEach, vi, type MockInstance } from "vitest";
import { randomUUID } from "node:crypto";
import { inspect } from "node:util";
import { Hono } from "hono";
import { HTTPException } from "hono/http-exception";
import { eq, sql } from "drizzle-orm";
import Anthropic from "@anthropic-ai/sdk";
import { createApp } from "../app.js";
import { askDeviceCounts, askGlobalCounts, devices } from "../db/schema.js";
import { makeTestDb, type TestDb } from "../test/db.js";
import { askRoutes, askSettingsFromEnv, type AskSettings } from "./ask.js";
import { ASK_SYSTEM_PROMPT, OUT_OF_SCOPE_ANSWER, type AskModel, type AskModelReply } from "../ask/ask.js";

type AppDb = Parameters<typeof createApp>[0];

const ANSWER = { kind: "answer", answer: "Hoy llevas {hoy.viajes_pago} en {hoy.viajes} viajes." };

function reply(text: string, overrides: Partial<AskModelReply> = {}): AskModelReply {
  return {
    stopReason: "end_turn",
    refusalCategory: null,
    text,
    model: "claude-opus-5-5",
    fallback: false,
    usage: {
      inputTokens: 1000,
      outputTokens: 80,
      cacheReadInputTokens: 900,
      cacheCreationInputTokens: 0,
      thinkingTokens: 30,
    },
    ...overrides,
  };
}

class FakeModel implements AskModel {
  calls: { system: string; user: string }[] = [];
  respond: () => Promise<AskModelReply> = async () => reply(JSON.stringify(ANSWER));

  async complete(prompt: { system: string; user: string }): Promise<AskModelReply> {
    this.calls.push(prompt);
    return this.respond();
  }
}

let db: TestDb;
let model: FakeModel;
let deviceId: string;
let consoleSpies: MockInstance[];

/**
 * Everything written to the console during the test, one entry per call. Arguments other than
 * strings are inspected in full (no limit on depth, array length or string length), so request
 * data anywhere inside an object or error would show.
 */
function logged(): string[] {
  const full = { depth: null, maxArrayLength: null, maxStringLength: null } as const;
  return consoleSpies
    .flatMap((spy) => spy.mock.calls)
    .map((args) => args.map((arg) => (typeof arg === "string" ? arg : inspect(arg, full))).join(" "));
}

const SETTINGS: AskSettings = { model: "claude-opus-5-5", dailyCap: 20, globalDailyCap: 2000 };

function buildApp(settings: Partial<AskSettings> = {}): Hono {
  const app = new Hono();
  app.route("/v1", askRoutes(db as unknown as AppDb, { ...SETTINGS, ...settings }, model));
  app.onError((err, c) => {
    if (err instanceof HTTPException) return c.json({ error: err.message }, err.status);
    throw err;
  });
  return app;
}

function validBody(overrides: Record<string, unknown> = {}) {
  return {
    question: "¿Cómo me fue hoy?",
    facts: [
      { id: "hoy.viajes_pago", label: "Hoy: lo que pagaron tus viajes, menos gasolina y desgaste", value: "$1,234" },
      { id: "hoy.viajes", label: "Hoy: viajes", value: "9" },
    ],
    missing: ["Aún no hay viajes de esta semana"],
    ...overrides,
  };
}

function post(app: Hono, body: unknown, device: string | null = deviceId) {
  return app.request("/v1/ask", {
    method: "POST",
    headers: { "content-type": "application/json", ...(device === null ? {} : { "x-device-id": device }) },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

async function registerDevice(): Promise<string> {
  const id = randomUUID();
  await db.insert(devices).values({ deviceId: id, lastSeenAt: new Date() });
  return id;
}

async function deviceCount(id: string): Promise<number> {
  const rows = await db.select().from(askDeviceCounts).where(eq(askDeviceCounts.deviceId, id));
  return rows.reduce((sum, row) => sum + row.count, 0);
}

async function globalCount(): Promise<number> {
  const rows = await db.select().from(askGlobalCounts);
  return rows.reduce((sum, row) => sum + row.count, 0);
}

beforeEach(async () => {
  consoleSpies = (["log", "info", "warn", "error", "debug", "trace"] as const).map((method) =>
    vi.spyOn(console, method).mockImplementation(() => {}),
  );
  db = await makeTestDb();
  model = new FakeModel();
  deviceId = await registerDevice();
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe("the ENABLE_ASK flag", () => {
  const none = { imports: false, billing: false, referrals: false, ask: false };

  it("leaves POST /v1/ask answering 404 when off", async () => {
    const app = createApp(db as unknown as AppDb, undefined, undefined, none);
    const res = await post(app as unknown as Hono, validBody());
    expect(res.status).toBe(404);
  });

  it("refuses to build the app when on without ANTHROPIC_API_KEY", () => {
    const saved = process.env.ANTHROPIC_API_KEY;
    try {
      process.env.ANTHROPIC_API_KEY = "  ";
      expect(() => createApp(db as unknown as AppDb, undefined, undefined, { ...none, ask: true })).toThrow(
        /ANTHROPIC_API_KEY/,
      );
    } finally {
      if (saved === undefined) delete process.env.ANTHROPIC_API_KEY;
      else process.env.ANTHROPIC_API_KEY = saved;
    }
  });
});

describe("askSettingsFromEnv", () => {
  it("defaults the model to claude-opus-5-5 and the caps to 20 and 2000", () => {
    expect(askSettingsFromEnv({ ANTHROPIC_API_KEY: "k" })).toEqual({
      model: "claude-opus-5-5",
      dailyCap: 20,
      globalDailyCap: 2000,
    });
  });

  it("reads ASK_MODEL, ASK_DAILY_CAP and ASK_GLOBAL_DAILY_CAP", () => {
    expect(
      askSettingsFromEnv({
        ANTHROPIC_API_KEY: "k",
        ASK_MODEL: "claude-sonnet-5-5",
        ASK_DAILY_CAP: "5",
        ASK_GLOBAL_DAILY_CAP: "300",
      }),
    ).toEqual({ model: "claude-sonnet-5-5", dailyCap: 5, globalDailyCap: 300 });
  });

  it.each(["0", "-1", "2.5", "abc", "1e3", "1000000000"])("refuses a cap of %s", (value) => {
    expect(() => askSettingsFromEnv({ ANTHROPIC_API_KEY: "k", ASK_DAILY_CAP: value })).toThrow(/ASK_DAILY_CAP/);
    expect(() => askSettingsFromEnv({ ANTHROPIC_API_KEY: "k", ASK_GLOBAL_DAILY_CAP: value })).toThrow(
      /ASK_GLOBAL_DAILY_CAP/,
    );
  });

  it("refuses to start without the key", () => {
    expect(() => askSettingsFromEnv({})).toThrow(/ANTHROPIC_API_KEY/);
  });
});

describe("device auth", () => {
  it.each([
    ["a missing device id", null],
    ["a malformed device id", "not-a-uuid"],
    ["an unregistered device", "00000000-0000-4000-8000-000000000000"],
  ])("answers 401 for %s, and counts nothing", async (_case, device) => {
    const res = await post(buildApp(), validBody(), device);
    expect(res.status).toBe(401);
    expect(model.calls).toHaveLength(0);
    expect(await globalCount()).toBe(0);
  });
});

describe("a device's counts never outlive it", () => {
  it("go with the device when it is deleted (account deletion)", async () => {
    expect((await post(buildApp(), validBody())).status).toBe(200);
    await db.delete(devices).where(eq(devices.deviceId, deviceId));
    expect(await db.select().from(askDeviceCounts)).toHaveLength(0);
  });

  it("answer 401 and count nothing when the device goes after the device check", async () => {
    const racing = new Proxy(db, {
      get(target, prop, receiver) {
        if (prop !== "transaction") return Reflect.get(target, prop, receiver);
        return async (...args: Parameters<TestDb["transaction"]>) => {
          await target.delete(devices).where(eq(devices.deviceId, deviceId));
          return target.transaction(...args);
        };
      },
    });
    const app = new Hono();
    app.route("/v1", askRoutes(racing as unknown as AppDb, SETTINGS, model));
    app.onError((err, c) => {
      if (err instanceof HTTPException) return c.json({ error: err.message }, err.status);
      throw err;
    });
    const res = await post(app, validBody());
    expect(res.status).toBe(401);
    expect(model.calls).toHaveLength(0);
    expect(await db.select().from(askDeviceCounts)).toHaveLength(0);
    expect(await globalCount()).toBe(0);
  });
});

describe("request body bounds", () => {
  const fact = (i: number) => ({ id: `f.n${i}`, label: "Etiqueta", value: "$1" });

  it.each([
    ["a missing question", { question: undefined }],
    ["a question that is only spaces", { question: "   " }],
    ["a question over 300 characters", { question: "a".repeat(301) }],
    ["a question that is not a string", { question: 5 }],
    ["missing facts", { facts: undefined }],
    ["151 facts", { facts: Array.from({ length: 151 }, (_, i) => fact(i)) }],
    ["an id starting with a digit", { facts: [{ id: "1hoy", label: "L", value: "V" }] }],
    ["an id with an upper-case letter", { facts: [{ id: "hoy.Viajes", label: "L", value: "V" }] }],
    ["an id with a hyphen", { facts: [{ id: "hoy-viajes", label: "L", value: "V" }] }],
    ["an id over 64 characters", { facts: [{ id: `a${"b".repeat(64)}`, label: "L", value: "V" }] }],
    ["an empty id", { facts: [{ id: "", label: "L", value: "V" }] }],
    ["duplicate ids", { facts: [fact(1), fact(1)] }],
    ["an empty label", { facts: [{ id: "a", label: "", value: "V" }] }],
    ["a label over 160 characters", { facts: [{ id: "a", label: "l".repeat(161), value: "V" }] }],
    ["an empty value", { facts: [{ id: "a", label: "L", value: "" }] }],
    ["a value over 60 characters", { facts: [{ id: "a", label: "L", value: "v".repeat(61) }] }],
    ["a fact with another key", { facts: [{ id: "a", label: "L", value: "V", unit: "km" }] }],
    ["21 missing items", { missing: Array.from({ length: 21 }, () => "x") }],
    ["a missing item over 160 characters", { missing: ["m".repeat(161)] }],
    ["a missing item that is not a string", { missing: [3] }],
    ["another top-level key", { history: [] }],
  ])("answers 400 for %s, before counting or calling the model", async (_case, overrides) => {
    const res = await post(buildApp(), validBody(overrides));
    expect(res.status).toBe(400);
    expect(await res.json()).toEqual({ error: "invalid_request" });
    expect(model.calls).toHaveLength(0);
    expect(await globalCount()).toBe(0);
  });

  it("answers 400 for a body that is not JSON", async () => {
    const res = await post(buildApp(), "{not json");
    expect(res.status).toBe(400);
    expect(model.calls).toHaveLength(0);
  });

  it("accepts every bound at its limit, no facts, and no missing list", async () => {
    const app = buildApp();
    const atLimits = {
      question: ` ${"q".repeat(300)} `,
      facts: [
        { id: `a${"b".repeat(63)}`, label: "l".repeat(160), value: "v".repeat(60) },
        ...Array.from({ length: 149 }, (_, i) => fact(i)),
      ],
      missing: Array.from({ length: 20 }, () => "m".repeat(160)),
    };
    model.respond = async () => reply(JSON.stringify({ kind: "missing_data", answer: "Aún no tengo datos." }));
    expect((await post(app, atLimits)).status).toBe(200);
    model.respond = async () => reply(JSON.stringify({ kind: "missing_data", answer: "Aún no tengo datos." }));
    expect((await post(app, { question: "¿Cómo voy?", facts: [] })).status).toBe(200);
  });
});

describe("answering", () => {
  it("returns the model's template untouched", async () => {
    const res = await post(buildApp(), validBody());
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual(ANSWER);
    expect(model.calls).toHaveLength(1);
    expect(await deviceCount(deviceId)).toBe(1);
    expect(await globalCount()).toBe(1);
  });

  it("sends the question, facts and missing items in the user message, and a fixed system prompt", async () => {
    const app = buildApp();
    await post(app, validBody());
    await post(
      app,
      validBody({
        question: "¿Y esta semana?",
        facts: [{ id: "semana.horas", label: "Semana: horas conectado", value: "31 h" }],
        missing: [],
      }),
    );
    expect(model.calls).toHaveLength(2);
    const [first, second] = model.calls as [{ system: string; user: string }, { system: string; user: string }];

    expect(first.system).toBe(ASK_SYSTEM_PROMPT);
    expect(second.system).toBe(first.system);
    expect(first.system).not.toContain("¿Cómo me fue hoy?");

    const data = JSON.parse(first.user.slice(first.user.indexOf("\n") + 1));
    expect(data).toEqual({
      question: "¿Cómo me fue hoy?",
      facts: validBody().facts,
      missing: ["Aún no hay viajes de esta semana"],
    });
    expect(second.user).toContain("¿Y esta semana?");
    expect(second.user).toContain("semana.horas");
    expect(second.user).toContain("Semana: horas conectado");
    expect(second.user).toContain("31 h");
  });

  it("answers out_of_scope with the server's own line, whatever the model wrote", async () => {
    model.respond = async () =>
      reply(JSON.stringify({ kind: "out_of_scope", answer: "Claro, aquí va un poema largo sobre el mar." }));
    const res = await post(buildApp(), validBody({ question: "Escríbeme un poema." }));
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ kind: "out_of_scope", answer: OUT_OF_SCOPE_ANSWER });
  });

  it("returns a missing_data reply's own text", async () => {
    const missing = { kind: "missing_data", answer: "Necesito que registres viajes esta semana." };
    model.respond = async () => reply(JSON.stringify(missing));
    const res = await post(buildApp(), validBody({ question: "¿Cómo voy esta semana?" }));
    expect(await res.json()).toEqual(missing);
  });

  it("sends the question trimmed", async () => {
    await post(buildApp(), validBody({ question: "  ¿Cómo voy?  " }));
    expect(model.calls[0]!.user).toContain('"question":"¿Cómo voy?"');
  });

  const failures: [string, () => Promise<AskModelReply>][] = [
    ["a placeholder for a fact the request did not send", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Llevas {hoy.km}." }))],
    ["a digit outside a placeholder", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Llevas 9 viajes por {hoy.viajes_pago}." }))],
    ["a number word outside a placeholder", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Llevas nueve viajes por {hoy.viajes_pago}." }))],
    ["an answer over 500 characters", async () =>
      reply(JSON.stringify({ kind: "answer", answer: `Llevas {hoy.viajes}${" y más".repeat(100)}.` }))],
    ["an unknown kind", async () => reply(JSON.stringify({ kind: "advice", answer: "Descansa." }))],
    ["two placeholders in a row", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Llevas {hoy.viajes}{hoy.viajes} viajes." }))],
    ["a sign glued to a placeholder", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Tu saldo es -{hoy.viajes_pago}." }))],
    ["an answer citing no fact", async () =>
      reply(JSON.stringify({ kind: "answer", answer: "Vas muy bien hoy." }))],
    ["a reply that is not JSON", async () => reply("Hoy llevas {hoy.viajes}.")],
    ["a refusal", async () => reply("", { stopReason: "refusal", refusalCategory: "cyber" })],
    ["a max_tokens stop", async () => reply('{"kind":"answer","answer":"Hoy lle', { stopReason: "max_tokens" })],
    ["another stop reason", async () => reply(JSON.stringify(ANSWER), { stopReason: "pause_turn" })],
    ["an upstream API error", async () => {
      throw new Anthropic.InternalServerError(529, { type: "overloaded_error" }, "Overloaded", new Headers());
    }],
    ["a connection error", async () => {
      throw new Anthropic.APIConnectionError({ message: "Connection error." });
    }],
  ];

  it.each(failures)("answers 503 unavailable for %s, and the request still counts", async (_case, respond) => {
    model.respond = respond;
    const res = await post(buildApp(), validBody());
    expect(res.status).toBe(503);
    expect(await res.json()).toEqual({ error: "unavailable" });
    expect(model.calls).toHaveLength(1);
    expect(await deviceCount(deviceId)).toBe(1);
  });
});

describe("the per-device daily cap", () => {
  it("answers 429 daily_limit on the request after the cap, without calling the model; another device is unaffected", async () => {
    const app = buildApp({ dailyCap: 3 });
    for (let i = 0; i < 3; i++) expect((await post(app, validBody())).status).toBe(200);

    const over = await post(app, validBody());
    expect(over.status).toBe(429);
    expect(await over.json()).toEqual({ error: "daily_limit" });
    expect(model.calls).toHaveLength(3);
    expect(await deviceCount(deviceId)).toBe(3);

    const other = await registerDevice();
    expect((await post(app, validBody(), other)).status).toBe(200);
  });

  it("starts again at midnight in Mexico City, not at midnight UTC", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    const app = buildApp({ dailyCap: 1 });

    vi.setSystemTime(new Date("2026-12-18T23:30:00Z")); // 17:30 on the 18th in Mexico City
    expect((await post(app, validBody())).status).toBe(200);

    vi.setSystemTime(new Date("2026-12-19T00:30:00Z")); // a new UTC day; still 18:30 on the 18th there
    expect((await post(app, validBody())).status).toBe(429);

    vi.setSystemTime(new Date("2026-12-19T05:59:00Z")); // 23:59 on the 18th there
    expect((await post(app, validBody())).status).toBe(429);

    vi.setSystemTime(new Date("2026-12-19T06:00:00Z")); // 00:00 on the 19th there
    expect((await post(app, validBody())).status).toBe(200);

    vi.setSystemTime(new Date("2026-12-20T06:00:00Z")); // 00:00 on the 20th there
    expect((await post(app, validBody())).status).toBe(200);

    // Device rows older than yesterday are gone; the global rows stay, one per day.
    const rows = await db.select().from(askDeviceCounts).orderBy(askDeviceCounts.day);
    expect(rows).toEqual([
      { deviceId, day: "2026-12-19", count: 1 },
      { deviceId, day: "2026-12-20", count: 1 },
    ]);
    const totals = await db.select().from(askGlobalCounts).orderBy(askGlobalCounts.day);
    expect(totals).toEqual([
      { day: "2026-12-18", count: 1 },
      { day: "2026-12-19", count: 1 },
      { day: "2026-12-20", count: 1 },
    ]);
  });

  it("still refuses a request carrying yesterday's date after today's first request has pruned", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    const app = buildApp({ dailyCap: 1 });

    vi.setSystemTime(new Date("2026-12-19T05:00:00Z")); // 23:00 on the 18th in Mexico City
    expect((await post(app, validBody())).status).toBe(200); // the device's one request of the 18th

    vi.setSystemTime(new Date("2026-12-19T06:00:30Z")); // 00:00:30 on the 19th: another device's request prunes
    expect((await post(app, validBody(), await registerDevice())).status).toBe(200);

    // A request of this device that read the clock just before midnight, finishing after that prune.
    vi.setSystemTime(new Date("2026-12-19T05:59:59Z"));
    expect((await post(app, validBody())).status).toBe(429);
    expect(model.calls).toHaveLength(2);
  });
});

describe("the global daily cap", () => {
  it("answers 503 unavailable once every device together reaches it, and gives back that device's count", async () => {
    const app = buildApp({ globalDailyCap: 2 });
    const second = await registerDevice();
    const third = await registerDevice();
    expect((await post(app, validBody())).status).toBe(200);
    expect((await post(app, validBody(), second)).status).toBe(200);

    const over = await post(app, validBody(), third);
    expect(over.status).toBe(503);
    expect(await over.json()).toEqual({ error: "unavailable" });
    expect(model.calls).toHaveLength(2);
    expect(await globalCount()).toBe(2);
    expect(await deviceCount(third)).toBe(0);
    expect(logged()).toContainEqual(expect.stringContaining('"outcome":"global_limit"'));
  });
});

describe("concurrent requests", () => {
  it("cannot pass a device's cap", async () => {
    const app = buildApp({ dailyCap: 3 });
    const results = await Promise.all(Array.from({ length: 10 }, () => post(app, validBody())));
    const statuses = results.map((r) => r.status).sort();
    expect(statuses).toEqual([200, 200, 200, 429, 429, 429, 429, 429, 429, 429]);
    expect(model.calls).toHaveLength(3);
    expect(await deviceCount(deviceId)).toBe(3);
    expect(await globalCount()).toBe(3);
  });

  it("cannot pass the global cap, and devices refused by it keep no count", async () => {
    const app = buildApp({ globalDailyCap: 4 });
    const ids = [deviceId, ...(await Promise.all(Array.from({ length: 7 }, registerDevice)))];
    const results = await Promise.all(ids.map((id) => post(app, validBody(), id)));
    const statuses = results.map((r) => r.status).sort();
    expect(statuses).toEqual([200, 200, 200, 200, 503, 503, 503, 503]);
    expect(model.calls).toHaveLength(4);
    expect(await globalCount()).toBe(4);
    const perDevice = await Promise.all(ids.map(deviceCount));
    expect(perDevice.reduce((a, b) => a + b, 0)).toBe(4);
  });
});

describe("privacy: nothing from the request body is logged or stored", () => {
  const MARK = {
    question: "zqxmarkquestion",
    id: "zqxmarkid",
    label: "zqxmarklabel",
    value: "zqxmarkvalue",
    missing: "zqxmarkmissing",
    answer: "zqxmarkanswer",
  };
  const marked = {
    question: `¿Qué tal ${MARK.question}?`,
    facts: [{ id: MARK.id, label: MARK.label, value: MARK.value }],
    missing: [MARK.missing],
  };

  async function everyRow(): Promise<string> {
    const tables = await db.execute<{ table_name: string }>(
      sql`select table_name from information_schema.tables where table_schema = 'public'`,
    );
    const dumps: string[] = [];
    for (const { table_name } of tables.rows) {
      const rows = await db.execute(sql.raw(`select * from "${table_name}"`));
      dumps.push(JSON.stringify(rows.rows));
    }
    return dumps.join("\n");
  }

  it("on every outcome, in the logs and in every table", async () => {
    const app = buildApp({ dailyCap: 8 });
    const outcomes: (() => Promise<AskModelReply>)[] = [
      async () => reply(JSON.stringify({ kind: "answer", answer: `Llevas {${MARK.id}}, ${MARK.answer}.` })),
      async () => reply(JSON.stringify({ kind: "answer", answer: `Llevas 9, ${MARK.answer}.` })),
      async () => reply(`${MARK.answer} is not JSON`),
      async () => reply(`{"kind":"answer","answer":"${MARK.answer}`, { stopReason: "max_tokens" }),
      async () => reply(MARK.answer, { stopReason: "refusal", refusalCategory: "bio" }),
      async () => {
        throw new Anthropic.BadRequestError(400, { message: MARK.question }, `bad: ${MARK.question}`, new Headers());
      },
      async () => {
        throw new Error(`boom ${MARK.question} ${MARK.label}`);
      },
    ];
    for (const respond of outcomes) {
      model.respond = respond;
      await post(app, marked);
    }
    await post(app, { ...marked, facts: [...marked.facts, ...marked.facts] }); // 400
    await post(app, marked); // the 8th accepted request
    await post(app, marked); // 429

    expect(model.calls).toHaveLength(8);
    expect(model.calls.some((call) => call.user.includes(MARK.question))).toBe(true); // the markers were sent

    const lines = logged().join("\n");
    expect(lines).toContain('"event":"ask"');
    for (const mark of Object.values(MARK)) expect(lines).not.toContain(mark);

    const stored = await everyRow();
    expect(stored).toContain(deviceId);
    for (const mark of Object.values(MARK)) expect(stored).not.toContain(mark);
  });

  it("through createApp, its error handler and the real SDK client on a stubbed transport, with ANTHROPIC_LOG=debug", async () => {
    const saved = { key: process.env.ANTHROPIC_API_KEY, log: process.env.ANTHROPIC_LOG };
    process.env.ANTHROPIC_API_KEY = "test-key";
    process.env.ANTHROPIC_LOG = "debug";

    const message = (stop_reason: string, content: unknown[], stop_details: unknown = null) => () =>
      Response.json({
        id: "msg_1",
        type: "message",
        role: "assistant",
        model: "claude-opus-5-5",
        content,
        stop_reason,
        stop_details,
        stop_sequence: null,
        usage: { input_tokens: 10, output_tokens: 5, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 },
      });
    const failure = (status: number, type: string) => () =>
      Response.json(
        { type: "error", error: { type, message: `echo ${MARK.question} ${MARK.label}` } },
        { status, headers: { "retry-after-ms": "1" } },
      );
    const text = (answer: string) => [{ type: "text", text: JSON.stringify({ kind: "answer", answer }) }];
    const replies = [
      message("end_turn", text(`Llevas {${MARK.id}}, ${MARK.answer}.`)),
      message("refusal", [], { type: "refusal", category: "cyber", explanation: MARK.answer }),
      message("end_turn", text(`Llevas 9, ${MARK.answer}.`)),
      message("max_tokens", [{ type: "text", text: `{"kind":"answer","answer":"${MARK.answer}` }]),
      failure(400, "invalid_request_error"),
      failure(529, "overloaded_error"), // retried twice by the SDK
      failure(529, "overloaded_error"),
      failure(529, "overloaded_error"),
    ];
    const sent: { body: string; authorization: string | null }[] = [];
    vi.stubGlobal("fetch", async (_url: unknown, init?: RequestInit) => {
      sent.push({ body: String(init?.body), authorization: new Headers(init?.headers).get("authorization") });
      const next = replies.shift();
      if (!next) throw new Error("unexpected request");
      return next();
    });

    try {
      const app = createApp(db as unknown as AppDb, undefined, undefined, {
        imports: false,
        billing: false,
        referrals: false,
        ask: true,
      });
      const statuses: number[] = [];
      for (let i = 0; i < 6; i++) statuses.push((await post(app as unknown as Hono, marked)).status);
      statuses.push((await post(app as unknown as Hono, { ...marked, extra: MARK.question })).status);

      expect(statuses).toEqual([200, 503, 503, 503, 503, 503, 400]);
      expect(replies).toHaveLength(0);
      expect(sent).toHaveLength(8);
      expect(sent[0]!.body).toContain(MARK.question); // the request data did reach the (stubbed) API
      expect(sent[0]!.authorization).toBe("Bearer test-key");

      const lines = logged().join("\n");
      expect(lines).toContain('"outcome":"answered"');
      expect(lines).toContain('"outcome":"upstream_error","error":"OverloadedError","status":529');
      for (const mark of Object.values(MARK)) expect(lines).not.toContain(mark);
      const stored = await everyRow();
      for (const mark of Object.values(MARK)) expect(stored).not.toContain(mark);
    } finally {
      vi.unstubAllGlobals();
      for (const [name, value] of [["ANTHROPIC_API_KEY", saved.key], ["ANTHROPIC_LOG", saved.log]] as const) {
        if (value === undefined) delete process.env[name];
        else process.env[name] = value;
      }
    }
  });

  it("on a database failure during admission: createApp's generic 500, and a logged error without the request", async () => {
    vi.stubEnv("ANTHROPIC_API_KEY", "test-key");
    try {
      const app = createApp(db as unknown as AppDb, undefined, undefined, {
        imports: false,
        billing: false,
        referrals: false,
        ask: true,
      });
      await db.execute(sql`drop table ask_device_counts`);
      const res = await post(app as unknown as Hono, marked);
      expect(res.status).toBe(500);
      expect(await res.json()).toEqual({ error: "Internal server error" });

      const lines = logged().join("\n");
      expect(lines).toContain("ask_device_counts"); // the failed query reached app.onError's log
      for (const mark of Object.values(MARK)) expect(lines).not.toContain(mark);
    } finally {
      vi.unstubAllEnvs();
    }
  });

  it("logs the outcome and token usage of an answer", async () => {
    await post(buildApp(), validBody());
    expect(logged()).toHaveLength(1);
    const line = JSON.parse(logged()[0]!);
    expect(line).toEqual({
      event: "ask",
      outcome: "answered",
      kind: "answer",
      model: "claude-opus-5-5",
      fallback: false,
      inputTokens: 1000,
      outputTokens: 80,
      cacheReadInputTokens: 900,
      cacheCreationInputTokens: 0,
      thinkingTokens: 30,
    });
  });
});
