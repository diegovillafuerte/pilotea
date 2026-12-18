/**
 * /v1/me tests — the derived `verified` (import/data verification) field added
 * for the driver-verification gate, and DELETE /v1/me's removal of the stored
 * import originals. Runs against pglite + a seeded session + in-memory storage.
 */

import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { Hono } from "hono";
import { randomUUID } from "node:crypto";
import { and, eq, sql } from "drizzle-orm";
import {
  askDeviceCounts,
  askGlobalCounts,
  devices,
  drivers,
  fixtureReports,
  imports,
  otpCodes,
  premiumGrants,
  referralCodes,
  referralRedemptions,
  sessions,
  subscriptions,
  weeklyAggregates,
} from "../db/schema.js";
import { createSession } from "../auth/sessions.js";
import { MemoryStorage } from "../imports/storage.js";
import { meRoutes } from "./me.js";
import { makeTestDb, type TestDb } from "../test/db.js";

/**
 * MemoryStorage whose deleteFile rejects for the keys in `failing` (an R2 outage), and can run a
 * one-shot `beforeDelete` hook to interleave a concurrent write mid-deletion.
 */
class FlakyStorage extends MemoryStorage {
  readonly failing = new Set<string>();
  beforeDelete: (() => Promise<void>) | null = null;

  override async deleteFile(key: string): Promise<void> {
    const hook = this.beforeDelete;
    this.beforeDelete = null;
    if (hook) await hook();
    if (this.failing.has(key)) {
      throw new Error(`Error al eliminar archivo de R2 (key: ${key}): service unavailable`);
    }
    return super.deleteFile(key);
  }
}

let db: TestDb;
let storage: FlakyStorage;
let app: Hono;
let token: string;
let driverId: string;

function asDb(d: TestDb) {
  return d as unknown as Parameters<typeof meRoutes>[0];
}

function getMe(auth = token) {
  return app.request("/v1/me", {
    headers: auth ? { authorization: `Bearer ${auth}` } : {},
  });
}

function patchMe(body: Record<string, unknown>, auth = token) {
  return app.request("/v1/me", {
    method: "PATCH",
    headers: {
      "content-type": "application/json",
      ...(auth ? { authorization: `Bearer ${auth}` } : {}),
    },
    body: JSON.stringify(body),
  });
}

function deleteMe(auth = token) {
  return app.request("/v1/me", {
    method: "DELETE",
    headers: auth ? { authorization: `Bearer ${auth}` } : {},
  });
}

async function seedImport(status: string) {
  await db
    .insert(imports)
    .values({ driverId, platform: "uber", uploadType: "pdf", fileKey: "k", status });
}

/**
 * Seed a parsed import whose originals exist in storage, keyed exactly like POST /v1/imports keys
 * them: one file → `{driverId}/{importId}.pdf`; several (DiDi) → `{driverId}/{importId}_{i}.png`,
 * comma-joined into `file_key`. Returns the object keys.
 */
async function seedStoredImport(owner: string, files = 1): Promise<string[]> {
  const importId = randomUUID();
  const keys =
    files === 1
      ? [`${owner}/${importId}.pdf`]
      : Array.from({ length: files }, (_, i) => `${owner}/${importId}_${i}.png`);
  await db.insert(imports).values({
    id: importId,
    driverId: owner,
    platform: files === 1 ? "uber" : "didi",
    uploadType: files === 1 ? "pdf" : "screenshot",
    fileKey: keys.join(","),
    status: "parsed",
  });
  for (const key of keys) await storage.uploadFile(key, Buffer.from("pii"));
  return keys;
}

beforeEach(async () => {
  db = await makeTestDb();
  storage = new FlakyStorage();
  app = new Hono();
  app.route("/v1", meRoutes(asDb(db), storage));
  const [driver] = await db
    .insert(drivers)
    .values({ phone: "+5215511114444", city: "CDMX" })
    .returning();
  driverId = driver!.id;
  token = await createSession(asDb(db), driverId);
});

describe("GET /v1/me — verified", () => {
  it("is false for a driver with no imports", async () => {
    const res = await getMe();
    expect(res.status).toBe(200);
    const body = (await res.json()) as { verified: boolean };
    expect(body.verified).toBe(false);
  });

  it("is true once the driver has a parsed import", async () => {
    await seedImport("parsed");
    const body = (await (await getMe()).json()) as { verified: boolean };
    expect(body.verified).toBe(true);
  });

  it("is false when the only import failed", async () => {
    await seedImport("failed");
    const body = (await (await getMe()).json()) as { verified: boolean };
    expect(body.verified).toBe(false);
  });

  it("revokes: parsed → true, then flipping the import off 'parsed' → false", async () => {
    await seedImport("parsed");
    expect(((await (await getMe()).json()) as { verified: boolean }).verified).toBe(true);

    // Flip the import away from 'parsed' (e.g. found fraudulent) → verification
    // is recomputed and drops, since it's derived from the imports table.
    await db
      .update(imports)
      .set({ status: "revoked" })
      .where(and(eq(imports.driverId, driverId), eq(imports.status, "parsed")));
    expect(((await (await getMe()).json()) as { verified: boolean }).verified).toBe(false);
  });

  it("PATCH /v1/me also returns verified", async () => {
    await seedImport("parsed");
    const res = await patchMe({ city: "Guadalajara" });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { verified: boolean; driver: { city: string } };
    expect(body.verified).toBe(true);
    expect(body.driver.city).toBe("Guadalajara");
  });

  it("does not leak another driver's parsed import", async () => {
    // A different driver's parsed import must not verify this driver.
    const [other] = await db
      .insert(drivers)
      .values({ phone: "+5215511115555", city: "CDMX" })
      .returning();
    await db
      .insert(imports)
      .values({ driverId: other!.id, platform: "uber", uploadType: "pdf", fileKey: "k", status: "parsed" });

    const body = (await (await getMe()).json()) as { verified: boolean };
    expect(body.verified).toBe(false);
  });

  it("401s without a bearer token", async () => {
    const res = await getMe("");
    expect(res.status).toBe(401);
  });
});

describe("DELETE /v1/me — stored import originals", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("deletes a single-file import's original along with the account", async () => {
    const keys = await seedStoredImport(driverId);
    expect(storage.keys()).toEqual(keys);

    const res = await deleteMe();
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ ok: true });
    expect(storage.keys()).toHaveLength(0);
    expect(await db.select().from(drivers).where(eq(drivers.id, driverId))).toHaveLength(0);
    expect(await db.select().from(imports)).toHaveLength(0);
  });

  it("deletes every original of a multi-file (DiDi) import", async () => {
    await seedStoredImport(driverId, 2);
    expect(storage.keys()).toHaveLength(2);

    expect((await deleteMe()).status).toBe(200);
    expect(storage.keys()).toHaveLength(0);
  });

  it("leaves other drivers' originals and imports alone", async () => {
    const [other] = await db
      .insert(drivers)
      .values({ phone: "+5215511115555", city: "CDMX" })
      .returning();
    await seedStoredImport(driverId);
    const theirs = await seedStoredImport(other!.id, 2);

    expect((await deleteMe()).status).toBe(200);
    expect(storage.keys().sort()).toEqual([...theirs].sort());
    expect(await db.select().from(imports).where(eq(imports.driverId, other!.id))).toHaveLength(1);
  });

  it("fails closed on a storage error: 503, account intact, and a retry finishes the job", async () => {
    const [stuck] = await seedStoredImport(driverId);
    await seedStoredImport(driverId, 2);
    storage.failing.add(stuck!);
    const logged = vi.spyOn(console, "error").mockImplementation(() => {});

    const res = await deleteMe();
    expect(res.status).toBe(503);
    expect(logged).toHaveBeenCalledOnce();

    // Postgres is untouched: the driver, its import rows (the only pointers to the originals) and
    // its session all survive, so the client can simply retry.
    expect(await db.select().from(drivers).where(eq(drivers.id, driverId))).toHaveLength(1);
    expect(await db.select().from(imports).where(eq(imports.driverId, driverId))).toHaveLength(2);
    expect((await getMe()).status).toBe(200);
    // Only the failed object remains; the others already went (deleteFile is idempotent).
    expect(storage.keys()).toEqual([stuck]);

    storage.failing.clear();
    const retry = await deleteMe();
    expect(retry.status).toBe(200);
    expect(storage.keys()).toHaveLength(0);
    expect(await db.select().from(drivers).where(eq(drivers.id, driverId))).toHaveLength(0);
  });

  it("409s instead of deleting when an import lands mid-deletion, and the retry removes it too", async () => {
    await seedStoredImport(driverId);
    // An import commits after the snapshot, while the snapshot's originals are being deleted.
    let late: string[] = [];
    storage.beforeDelete = async () => {
      late = await seedStoredImport(driverId, 2);
    };

    const res = await deleteMe();
    expect(res.status).toBe(409);
    // The account survives with the late import's originals still pointed at by its row.
    expect(await db.select().from(drivers).where(eq(drivers.id, driverId))).toHaveLength(1);
    expect(storage.keys().sort()).toEqual([...late].sort());

    const retry = await deleteMe();
    expect(retry.status).toBe(200);
    expect(storage.keys()).toHaveLength(0);
    expect(await db.select().from(drivers).where(eq(drivers.id, driverId))).toHaveLength(0);
  });
});

/**
 * Every table in the schema, by whether a row in it can be tied to one driver. A table added later
 * fails the erasure test below until it is placed here, so account deletion is decided for it.
 */
const DRIVER_LINKED_TABLES = [
  "ask_device_counts",
  "devices",
  "drivers",
  "fixture_reports",
  "imports",
  "otp_codes",
  "premium_grants",
  "referral_codes",
  "referral_redemptions",
  "sessions",
  "subscriptions",
  "weekly_aggregates",
];
const UNLINKED_TABLES = [
  "app_config",
  "ask_global_counts",
  "fiscal_config",
  "otp_send_counts",
  "parser_bundle_revision",
  "parser_configs",
  "population_stats",
  "telemetry_batches",
  "telemetry_counters",
];

/** Rows of `table` whose JSON form contains `needle` anywhere (an id, a phone, a device id). */
async function rowsMentioning(table: string, needle: string): Promise<number> {
  const result = await db.execute(
    sql`select count(*)::int as n from ${sql.identifier(table)} t where row_to_json(t)::text like ${`%${needle}%`}`,
  );
  return (result.rows[0] as { n: number }).n;
}

describe("DELETE /v1/me — erases every row tied to the account", () => {
  const PHONE = "+5215511114444";
  const OTHER_PHONE = "+5215511115555";
  const DEVICE = "0f0f0f0f-1111-4222-8333-444444444444";
  const SECOND_DEVICE = "0f0f0f0f-5555-4666-8777-888888888888";
  const STRANGER_DEVICE = "0f0f0f0f-9999-4aaa-8bbb-cccccccccccc";

  function snapshot(deviceId: string) {
    return {
      deviceId,
      hostPackage: "com.ubercab.driver",
      reason: "NO_SPEC",
      snapshot: { packageName: "com.ubercab.driver", nodes: [] },
    };
  }

  it("leaves no row naming the driver, its phone or its devices, and nothing in storage", async () => {
    const [other] = await db.insert(drivers).values({ phone: OTHER_PHONE }).returning();
    const otherId = other!.id;
    await db.update(drivers).set({ anonymousDeviceId: DEVICE }).where(eq(drivers.id, driverId));

    // The account's own rows, one in every table a driver can reach.
    await db.insert(otpCodes).values([
      { phone: PHONE, codeHash: "a".repeat(64), expiresAt: new Date(), consumedAt: new Date() },
      { phone: PHONE, codeHash: "b".repeat(64), expiresAt: new Date(Date.now() + 600_000) },
    ]);
    await db.insert(devices).values([
      { deviceId: DEVICE, driverId },
      { deviceId: SECOND_DEVICE, driverId },
    ]);
    await db.insert(fixtureReports).values([snapshot(DEVICE), snapshot(SECOND_DEVICE)]);
    await db.insert(askDeviceCounts).values([
      { deviceId: DEVICE, day: "2026-12-18", count: 3 },
      { deviceId: SECOND_DEVICE, day: "2026-12-18", count: 1 },
    ]);
    await db.insert(askGlobalCounts).values({ day: "2026-12-18", count: 5 });
    await db.insert(weeklyAggregates).values({
      driverId,
      platform: "uber",
      weekStart: "2026-11-02",
      netEarnings: "1000.00",
    });
    await seedStoredImport(driverId);
    await db
      .insert(subscriptions)
      .values({ driverId, purchaseToken: "token-of-this-account", productId: "premium_monthly" });
    await db.insert(referralCodes).values({ driverId, code: "MINEMINE" });
    const [theirCode] = await db
      .insert(referralCodes)
      .values({ driverId: otherId, code: "THEIRSAA" })
      .returning();
    await db
      .insert(referralRedemptions)
      .values({ codeId: theirCode!.id, redeemerDriverId: driverId, redeemerDeviceId: DEVICE });
    await db.insert(premiumGrants).values({ driverId, days: 14, reason: "referral_redeemer" });

    // Someone else's rows, which must survive.
    await db.insert(otpCodes).values({
      phone: OTHER_PHONE,
      codeHash: "c".repeat(64),
      expiresAt: new Date(Date.now() + 600_000),
    });
    await db.insert(devices).values({ deviceId: STRANGER_DEVICE });
    await db.insert(fixtureReports).values(snapshot(STRANGER_DEVICE));
    await db.insert(askDeviceCounts).values({ deviceId: STRANGER_DEVICE, day: "2026-12-18", count: 1 });
    await db.insert(premiumGrants).values({ driverId: otherId, days: 14, reason: "referral_referrer" });

    const tables = (
      await db.execute(
        sql`select table_name from information_schema.tables where table_schema = 'public' and table_type = 'BASE TABLE'`,
      )
    ).rows.map((r) => (r as { table_name: string }).table_name);
    expect(tables.sort()).toEqual([...DRIVER_LINKED_TABLES, ...UNLINKED_TABLES].sort());

    const res = await deleteMe();
    expect(res.status).toBe(200);

    for (const table of tables) {
      for (const needle of [driverId, PHONE, DEVICE, SECOND_DEVICE]) {
        expect({ table, needle, rows: await rowsMentioning(table, needle) }).toEqual({
          table,
          needle,
          rows: 0,
        });
      }
    }
    expect(storage.keys()).toHaveLength(0);
    expect(await db.select().from(sessions)).toHaveLength(0);

    expect(await rowsMentioning("drivers", otherId)).toBe(1);
    expect(await rowsMentioning("otp_codes", OTHER_PHONE)).toBe(1);
    expect(await rowsMentioning("devices", STRANGER_DEVICE)).toBe(1);
    expect(await rowsMentioning("fixture_reports", STRANGER_DEVICE)).toBe(1);
    expect(await rowsMentioning("ask_device_counts", STRANGER_DEVICE)).toBe(1);
    expect(await db.select().from(askGlobalCounts)).toEqual([{ day: "2026-12-18", count: 5 }]);
    expect(await rowsMentioning("premium_grants", otherId)).toBe(1);
  });
});
