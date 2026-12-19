/**
 * POST /v1/telemetry intake bounds and idempotent batches, and the health report's resistance to
 * what the intake used to accept. Runs against an in-memory pglite DB.
 */

import { describe, it, expect, beforeEach } from "vitest";
import { Hono } from "hono";
import { telemetryCounters } from "../db/schema.js";
import { telemetryRoutes } from "./telemetry.js";
import { computeAlerts } from "../telemetry/alerts.js";
import { makeTestDb, type TestDb } from "../test/db.js";

let db: TestDb;
let app: Hono;

const asDb = (d: TestDb) => d as unknown as Parameters<typeof telemetryRoutes>[0];

function dayString(daysFromToday: number): string {
  return new Date(Date.now() + daysFromToday * 86_400_000).toISOString().slice(0, 10);
}

const bucket = (over: Record<string, unknown> = {}) => ({
  hostPackage: "com.ubercab.driver",
  hostVersion: "451200",
  specVersion: 3,
  attempts: 10,
  successes: 9,
  failures: 1,
  day: dayString(0),
  ...over,
});

function upload(body: unknown) {
  return app.request("/v1/telemetry", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
}

async function stored() {
  return db.select().from(telemetryCounters);
}

beforeEach(async () => {
  db = await makeTestDb();
  app = new Hono();
  app.route("/v1", telemetryRoutes(asDb(db)));
});

describe("POST /v1/telemetry bounds", () => {
  it.each([
    ["a spec version past the 32-bit range", { specVersion: 2_147_483_648 }],
    ["more outcomes than attempts", { attempts: 5, successes: 4, failures: 2 }],
    ["a day more than one day ahead", { day: dayString(2) }],
    ["a day more than 30 days back", { day: dayString(-31) }],
    ["a day that is not a date", { day: "2026-13-45" }],
  ])("refuses %s", async (_what, over) => {
    const res = await upload(bucket(over));
    expect(res.status).toBe(400);
    expect(await stored()).toHaveLength(0);
  });

  it("clamps a bucket above the per-upload cap, as a 0.3.0 phone sends after a long shift", async () => {
    // 0.3.0 counts every screen it looked at; three hours at one a second is 10,800 attempts.
    const res = await upload(bucket({ attempts: 10_800, successes: 300, failures: 10_500 }));
    expect(res.status).toBe(200);
    const [row] = await stored();
    expect([row!.attempts, row!.successes, row!.failures]).toEqual([10_000, 300, 9_700]);
  });

  it("accepts tomorrow (a phone ahead of the server) and 30 days back", async () => {
    expect((await upload(bucket({ day: dayString(1) }))).status).toBe(200);
    expect((await upload(bucket({ day: dayString(-30) }))).status).toBe(200);
  });

  it("keeps accepting a bucket whose count reached the column's maximum", async () => {
    await db.insert(telemetryCounters).values({ ...bucket(), attempts: 2_147_483_000 });
    const res = await upload(bucket({ attempts: 10_000, successes: 10_000, failures: 0 }));
    expect(res.status).toBe(200);
    const [row] = await stored();
    expect(row!.attempts).toBe(2_147_483_647);
  });
});

describe("POST /v1/telemetry batches", () => {
  const BATCH = "5f2b1c3d-8e9a-4b7c-9d6e-1a2b3c4d5e6f";

  it("adds a batch once, however many times it is retried", async () => {
    expect((await upload({ ...bucket(), batchId: BATCH })).status).toBe(200);
    const retry = await upload({ ...bucket(), batchId: BATCH });
    expect(retry.status).toBe(200);
    const [row] = await stored();
    expect(row!.attempts).toBe(10);
  });

  it("adds different batches and uploads without a batch id, as before", async () => {
    await upload({ ...bucket(), batchId: BATCH });
    await upload({ ...bucket(), batchId: "6f2b1c3d-8e9a-4b7c-9d6e-1a2b3c4d5e6f" });
    await upload(bucket());
    const [row] = await stored();
    expect(row!.attempts).toBe(30);
  });

  it.each([
    ["other counts", { attempts: 20, successes: 19 }],
    ["another bucket", { hostVersion: "451300" }],
  ])("refuses a batch id already used for %s (409), adding nothing", async (_what, over) => {
    await upload({ ...bucket(), batchId: BATCH });
    const reused = await upload({ ...bucket(over), batchId: BATCH });
    expect(reused.status).toBe(409);
    const rows = await stored();
    expect(rows.map((r) => [r.hostVersion, r.attempts])).toEqual([["451200", 10]]);
  });

  it("refuses a batch id that is not a UUID", async () => {
    expect((await upload({ ...bucket(), batchId: "retry-1" })).status).toBe(400);
  });
});

describe("health report", () => {
  it("adds counts past the 32-bit range without failing", async () => {
    const big = { attempts: 2_000_000_000, successes: 1_000_000_000, failures: 1_000_000_000 };
    await db.insert(telemetryCounters).values([
      { ...bucket(), ...big, specVersion: 1 },
      { ...bucket(), ...big, specVersion: 2 },
    ]);
    const [stat] = await computeAlerts(asDb(db) as unknown as Parameters<typeof computeAlerts>[0]);
    expect(stat!.attempts).toBe(4_000_000_000);
    expect(stat!.failureRate).toBe(0.5);
  });

  it("leaves out days after today", async () => {
    await db.insert(telemetryCounters).values([
      { ...bucket(), attempts: 100, successes: 100, failures: 0 },
      { ...bucket(), attempts: 900, successes: 900, failures: 0, day: dayString(3) },
    ]);
    const [stat] = await computeAlerts(asDb(db) as unknown as Parameters<typeof computeAlerts>[0]);
    expect(stat!.attempts).toBe(100);
  });
});
