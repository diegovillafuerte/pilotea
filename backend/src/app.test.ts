/**
 * API skeleton smoke tests — exercise each v1 route against an in-memory
 * pglite database via the Hono app's fetch handler (no network).
 */

import { describe, it, expect, beforeAll } from "vitest";
import { createApp } from "./app.js";
import { featuresFromEnv, type Features } from "./features.js";
import { drivers } from "./db/schema.js";
import { createSession } from "./auth/sessions.js";
import { makeTestDb, type TestDb } from "./test/db.js";

let db: TestDb;
let app: ReturnType<typeof createApp>;
let driverId: string;
// A real bearer header backed by a session row (auth is no longer a stub).
let BEARER: { authorization: string };

beforeAll(async () => {
  db = await makeTestDb({ seed: true });
  // createApp expects the runtime Database type; pglite TestDb is structurally
  // compatible for the query surface the routes use.
  app = createApp(db as unknown as Parameters<typeof createApp>[0]);
  const [d] = await db
    .insert(drivers)
    .values({ phone: "+5215512345678", city: "cdmx", tier: "free" })
    .returning();
  driverId = d!.id;
  const token = await createSession(db as unknown as Parameters<typeof createSession>[0], driverId);
  BEARER = { authorization: `Bearer ${token}` };
});

describe("GET /health", () => {
  it("reports ok", async () => {
    const res = await app.request("/health");
    expect(res.status).toBe(200);
    expect(await res.json()).toMatchObject({ status: "ok", service: "kompara-backend" });
  });
});

describe("GET /v1/benchmarks", () => {
  it("returns seeded population_stats for a city/platform", async () => {
    const res = await app.request("/v1/benchmarks?city=cdmx&platform=uber");
    expect(res.status).toBe(200);
    const body = (await res.json()) as { stats: unknown[] };
    // 6 metrics seeded per city/platform/period (5 efficiency + net_earnings — B-085)
    expect(body.stats.length).toBe(6);
  });

  it("400s when required query params are missing", async () => {
    const res = await app.request("/v1/benchmarks?city=cdmx");
    expect(res.status).toBe(400);
  });
});

describe("POST /v1/aggregates", () => {
  const payload = () => ({
    platform: "uber",
    weekStart: "2026-06-01",
    netEarnings: 4200.5,
    grossEarnings: 5600,
    totalTrips: 120,
    earningsPerTrip: 46.67,
    source: "captured" as const,
  });

  it("rejects requests without a bearer token", async () => {
    const res = await app.request("/v1/aggregates", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(payload()),
    });
    expect(res.status).toBe(401);
  });

  it("upserts a weekly aggregate and is idempotent on the unique key", async () => {
    const first = await app.request("/v1/aggregates", {
      method: "POST",
      headers: { "content-type": "application/json", ...BEARER },
      body: JSON.stringify(payload()),
    });
    expect(first.status).toBe(200);
    const firstBody = (await first.json()) as { aggregate: { driverId: string } };
    // The row belongs to the session's driver, not anything client-supplied.
    expect(firstBody.aggregate.driverId).toBe(driverId);

    // Same driver × platform × week, different totals -> updates the same row.
    const second = await app.request("/v1/aggregates", {
      method: "POST",
      headers: { "content-type": "application/json", ...BEARER },
      body: JSON.stringify({ ...payload(), totalTrips: 130 }),
    });
    expect(second.status).toBe(200);
    const body = (await second.json()) as { aggregate: { totalTrips: number } };
    expect(body.aggregate.totalTrips).toBe(130);
  });

  it("ignores a client-supplied driverId and writes under the session driver", async () => {
    const res = await app.request("/v1/aggregates", {
      method: "POST",
      headers: { "content-type": "application/json", ...BEARER },
      body: JSON.stringify({
        ...payload(),
        driverId: "00000000-0000-4000-8000-000000000000",
      }),
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { aggregate: { driverId: string } };
    expect(body.aggregate.driverId).toBe(driverId);
  });
});

describe("POST /v1/telemetry", () => {
  it("accumulates counters on the unique key", async () => {
    const base = {
      hostPackage: "com.ubercab.driver",
      hostVersion: "4.500.10",
      specVersion: 3,
      day: new Date().toISOString().slice(0, 10),
    };
    const r1 = await app.request("/v1/telemetry", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ ...base, attempts: 10, successes: 9, failures: 1 }),
    });
    expect(r1.status).toBe(200);

    const r2 = await app.request("/v1/telemetry", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ ...base, attempts: 5, successes: 5, failures: 0 }),
    });
    const body = (await r2.json()) as { counter: { attempts: number; successes: number } };
    expect(body.counter.attempts).toBe(15);
    expect(body.counter.successes).toBe(14);
  });
});

describe("GET /v1/parser-configs", () => {
  it("returns an empty list when no specs exist for a package", async () => {
    const res = await app.request("/v1/parser-configs?package=com.ubercab.driver");
    expect(res.status).toBe(200);
    const body = (await res.json()) as { configs: unknown[] };
    expect(body.configs).toEqual([]);
  });
});

describe("routers the 0.3.x app does not call", () => {
  const dormant: [keyof Features, string, string][] = [
    ["imports", "POST", "/v1/imports"],
    ["billing", "POST", "/v1/subscriptions/sync"],
    ["billing", "POST", "/v1/rtdn"],
    ["referrals", "GET", "/v1/referrals/mine"],
    ["referrals", "POST", "/v1/referrals/redeem"],
    ["referrals", "GET", "/v1/admin/partners"],
    ["referrals", "POST", "/v1/admin/partners"],
    ["ask", "POST", "/v1/ask"],
  ];
  const none: Features = { imports: false, billing: false, referrals: false, ask: false };

  it("are off unless their variable is exactly \"true\"", () => {
    expect(featuresFromEnv({})).toEqual(none);
    expect(
      featuresFromEnv({ ENABLE_IMPORTS: "1", ENABLE_BILLING: "yes", ENABLE_REFERRALS: "TRUE", ENABLE_ASK: "on" }),
    ).toEqual(none);
    expect(
      featuresFromEnv({
        ENABLE_IMPORTS: "true",
        ENABLE_BILLING: "true",
        ENABLE_REFERRALS: "true",
        ENABLE_ASK: "true",
      }),
    ).toEqual({ imports: true, billing: true, referrals: true, ask: true });
  });

  it.each(dormant)("%s off: %s %s answers 404", async (_feature, method, path) => {
    const off = createApp(db as unknown as Parameters<typeof createApp>[0], undefined, undefined, none);
    const res = await off.request(path, {
      method,
      headers: { "content-type": "application/json", ...BEARER },
      ...(method === "POST" ? { body: "{}" } : {}),
    });
    expect(res.status).toBe(404);
  });

  it.each(dormant)("%s on: %s %s is served", async (feature, method, path) => {
    const savedKey = process.env.ANTHROPIC_API_KEY;
    process.env.ANTHROPIC_API_KEY = "test-key"; // ENABLE_ASK refuses to build without one; no call is made
    try {
      const on = createApp(db as unknown as Parameters<typeof createApp>[0], undefined, undefined, {
        ...none,
        [feature]: true,
      });
      const res = await on.request(path, {
        method,
        headers: { "content-type": "application/json" },
        ...(method === "POST" ? { body: "{}" } : {}),
      });
      expect(res.status).not.toBe(404);
    } finally {
      if (savedKey === undefined) delete process.env.ANTHROPIC_API_KEY;
      else process.env.ANTHROPIC_API_KEY = savedKey;
    }
  });
});

describe("request body bounds", () => {
  it("refuses a JSON body over 64 KiB before parsing it", async () => {
    const res = await app.request("/v1/telemetry", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ hostPackage: "x".repeat(70 * 1024) }),
    });
    expect(res.status).toBe(413);
  });

  it("refuses an import whose declared size is over two files' limit", async () => {
    const on = createApp(db as unknown as Parameters<typeof createApp>[0], undefined, undefined, {
      imports: true,
      billing: false,
      referrals: false,
      ask: false,
    });
    const res = await on.request("/v1/imports", {
      method: "POST",
      headers: {
        ...BEARER,
        "content-type": "multipart/form-data; boundary=x",
        "content-length": String(22 * 1024 * 1024),
      },
      body: "--x--",
    });
    expect(res.status).toBe(413);
  });
});

describe("production configuration", () => {
  it("refuses to build the app on development or sandbox sign-in, or development storage", () => {
    const saved = { ...process.env };
    try {
      for (const key of Object.keys(process.env)) {
        if (key.startsWith("TWILIO_") || key.startsWith("R2_")) delete process.env[key];
      }
      process.env.NODE_ENV = "production";
      expect(() => createApp(db as unknown as Parameters<typeof createApp>[0])).toThrow(/TWILIO_/);
      process.env.TWILIO_ACCOUNT_SID = "AC123";
      process.env.TWILIO_AUTH_TOKEN = "tok";
      expect(() => createApp(db as unknown as Parameters<typeof createApp>[0])).toThrow(
        /TWILIO_WHATSAPP_FROM, TWILIO_TEMPLATE_SID/,
      );
      process.env.TWILIO_WHATSAPP_FROM = "whatsapp:+1";
      process.env.TWILIO_TEMPLATE_SID = "HXapproved";
      expect(() => createApp(db as unknown as Parameters<typeof createApp>[0])).toThrow(/R2_/);
    } finally {
      process.env = saved;
    }
  });
});
