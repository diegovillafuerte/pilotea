/**
 * WhatsApp OTP auth flow tests — run end-to-end against an in-memory pglite DB
 * via the Hono app's fetch handler, with a fake message sender that captures
 * the OTP code that would have been sent over WhatsApp.
 *
 * Covers: happy path, wrong code, expiry, per-phone rate limit, session auth on
 * /v1/me, anonymous device → account merge, and logout revocation.
 */

import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { sql } from "drizzle-orm";
import { drizzle } from "drizzle-orm/pglite";
import { createApp } from "../app.js";
import * as schema from "../db/schema.js";
import { devices, drivers, otpCodes, otpSendCounts, sessions } from "../db/schema.js";
import { OTP_GLOBAL_MAX_PER_HOUR, OTP_MAX_ATTEMPTS } from "../auth/tokens.js";
import type { MessageSender } from "../auth/message-sender.js";
import { AnthropicVisionClient } from "../imports/claude.js";
import { MemoryStorage } from "../imports/storage.js";
import { makeTestDb, type TestDb } from "../test/db.js";

/** Fake sender that records the last code sent per phone. */
class FakeSender implements MessageSender {
  readonly sent: { phone: string; code: string }[] = [];
  async sendOtp(phone: string, code: string): Promise<void> {
    this.sent.push({ phone, code });
  }
  lastCodeFor(phone: string): string | undefined {
    return [...this.sent].reverse().find((s) => s.phone === phone)?.code;
  }
}

let db: TestDb;
let sender: FakeSender;
let storage: MemoryStorage;
let app: ReturnType<typeof createApp>;

const PHONE = "+5215598765432";

function asDb(d: TestDb) {
  return d as unknown as Parameters<typeof createApp>[0];
}

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- response bodies are asserted field-by-field
async function json(res: Response): Promise<any> {
  return res.json();
}

function post(path: string, body: unknown, headers: Record<string, string> = {}) {
  return app.request(path, {
    method: "POST",
    headers: { "content-type": "application/json", ...headers },
    body: JSON.stringify(body),
  });
}

beforeEach(async () => {
  db = await makeTestDb();
  sender = new FakeSender();
  storage = new MemoryStorage();
  app = createApp(asDb(db), sender, storage);
});

describe("POST /v1/auth/otp/request", () => {
  it("sends a 6-digit code and always returns 200", async () => {
    const res = await post("/v1/auth/otp/request", { phone: PHONE });
    expect(res.status).toBe(200);
    expect(await json(res)).toEqual({ ok: true });
    const code = sender.lastCodeFor(PHONE);
    expect(code).toMatch(/^\d{6}$/);
  });

  it("does not store the plaintext code (hashed at rest)", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const code = sender.lastCodeFor(PHONE)!;
    const rows = await db.select().from(otpCodes);
    expect(rows).toHaveLength(1);
    expect(rows[0]!.codeHash).not.toBe(code);
    expect(rows[0]!.codeHash).toHaveLength(64);
  });

  it("400s on a malformed phone", async () => {
    const res = await post("/v1/auth/otp/request", { phone: "not-a-phone" });
    expect(res.status).toBe(400);
  });

  it("rate limits to 3 requests per phone, still returning 200 (no enumeration)", async () => {
    for (let i = 0; i < 3; i++) {
      const r = await post("/v1/auth/otp/request", { phone: PHONE });
      expect(r.status).toBe(200);
    }
    // 4th within the window is silently dropped — response shape is identical.
    const fourth = await post("/v1/auth/otp/request", { phone: PHONE });
    expect(fourth.status).toBe(200);
    expect(await json(fourth)).toEqual({ ok: true });

    const rows = await db.select().from(otpCodes);
    expect(rows).toHaveLength(3); // 4th never created a code
    expect(sender.sent).toHaveLength(3); // 4th never sent
  });
});

describe("POST /v1/auth/otp/verify", () => {
  it("happy path: creates a new driver, mints a session, returns the profile", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const code = sender.lastCodeFor(PHONE)!;

    const res = await post("/v1/auth/otp/verify", { phone: PHONE, code });
    expect(res.status).toBe(200);
    const body = await json(res);
    expect(body.token).toMatch(/^[0-9a-f]{64}$/);
    expect(body.driver).toMatchObject({ phone: PHONE, tier: "free" });
    expect(body.driver.id).toBeTruthy();

    const drvRows = await db.select().from(drivers);
    expect(drvRows).toHaveLength(1);
  });

  it("returns the existing driver on a repeat login (no duplicate)", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const first = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
    });
    const firstId = (await json(first)).driver.id;

    await post("/v1/auth/otp/request", { phone: PHONE });
    const second = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
    });
    const secondId = (await json(second)).driver.id;

    expect(secondId).toBe(firstId);
    expect(await db.select().from(drivers)).toHaveLength(1);
  });

  it("rejects a wrong code with 401 and creates no driver", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const res = await post("/v1/auth/otp/verify", { phone: PHONE, code: "000000" });
    expect(res.status).toBe(401);
    expect(await db.select().from(drivers)).toHaveLength(0);
  });

  it("rejects an expired code with 401", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const code = sender.lastCodeFor(PHONE)!;
    // Force the code to be expired.
    await db.update(otpCodes).set({ expiresAt: new Date(Date.now() - 1000) });

    const res = await post("/v1/auth/otp/verify", { phone: PHONE, code });
    expect(res.status).toBe(401);
  });

  it("anonymous → account merge: claims the device and tags the driver", async () => {
    const deviceId = "11111111-2222-4333-8444-555555555555"; // valid UUID v4
    // Device was registered anonymously first.
    await post("/v1/devices/register", { deviceId });

    await post("/v1/auth/otp/request", { phone: PHONE });
    const res = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
      deviceId,
    });
    expect(res.status).toBe(200);
    const driverId = (await json(res)).driver.id;

    const [device] = await db.select().from(devices).where(sql`device_id = ${deviceId}`);
    expect(device!.driverId).toBe(driverId);

    const [driver] = await db.select().from(drivers).where(sql`id = ${driverId}`);
    expect(driver!.anonymousDeviceId).toBe(deviceId);
  });
});

describe("one-time codes under concurrent requests", () => {
  it("a burst of wrong guesses still spends the code's attempts", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const code = sender.lastCodeFor(PHONE)!;
    const wrong = code === "000000" ? "111111" : "000000";

    const guesses = await Promise.all(
      Array.from({ length: OTP_MAX_ATTEMPTS * 2 }, () =>
        post("/v1/auth/otp/verify", { phone: PHONE, code: wrong }),
      ),
    );
    expect(guesses.every((r) => r.status === 401)).toBe(true);

    const res = await post("/v1/auth/otp/verify", { phone: PHONE, code });
    expect(res.status).toBe(401);
    expect(await db.select().from(sessions)).toHaveLength(0);
  });

  it("a code verified twice at once signs in once", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const code = sender.lastCodeFor(PHONE)!;

    const results = await Promise.all(
      Array.from({ length: 5 }, () => post("/v1/auth/otp/verify", { phone: PHONE, code })),
    );
    expect(results.filter((r) => r.status === 200)).toHaveLength(1);
    expect(await db.select().from(sessions)).toHaveLength(1);
  });

  it("an older code dies when a newer one is used", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const older = sender.lastCodeFor(PHONE)!;
    await post("/v1/auth/otp/request", { phone: PHONE });
    const newer = sender.lastCodeFor(PHONE)!;

    expect((await post("/v1/auth/otp/verify", { phone: PHONE, code: newer })).status).toBe(200);
    expect((await post("/v1/auth/otp/verify", { phone: PHONE, code: older })).status).toBe(401);
  });

  it("a burst of requests for one phone sends no more than its limit", async () => {
    await Promise.all(Array.from({ length: 10 }, () => post("/v1/auth/otp/request", { phone: PHONE })));
    expect(sender.sent).toHaveLength(3);
    expect(await db.select().from(otpCodes)).toHaveLength(3);
  });
});

describe("one lock per phone", () => {
  // pglite runs one transaction at a time, so two of these cannot be raced here (TD-V4-50 (1)).
  // The statements each path sends show the order instead: the phone's lock first, then any row
  // lock. Issuing, verifying and deleting the account therefore run one after another for a phone:
  // a code issued during a verification is not consumed by it, a deletion and a verification never
  // hold each other's rows, and no code lands unseen by a deletion.
  const ROW_LOCK = /\bfor update\b|^\s*(insert into|update|delete from)\b/i;

  it("issuing, verifying and deleting each take the phone's lock before any row lock", async () => {
    const log: { query: string; params: unknown[] }[] = [];
    const logged = drizzle(db.$client, {
      schema,
      logger: { logQuery: (query, params) => void log.push({ query, params }) },
    });
    const loggedApp = createApp(
      logged as unknown as Parameters<typeof createApp>[0],
      sender,
      storage,
    );
    const order = async (path: string, init: RequestInit) => {
      log.length = 0;
      const res = await loggedApp.request(path, init);
      const lock = log.findIndex((s) => s.query.includes("pg_advisory_xact_lock"));
      const rowLock = log.findIndex((s) => ROW_LOCK.test(s.query));
      const first = lock >= 0 && lock < rowLock;
      return { status: res.status, key: log[lock]?.params, first, res };
    };
    const json = { "content-type": "application/json" };

    const issued = await order("/v1/auth/otp/request", {
      method: "POST",
      headers: json,
      body: JSON.stringify({ phone: PHONE }),
    });
    const verified = await order("/v1/auth/otp/verify", {
      method: "POST",
      headers: json,
      body: JSON.stringify({ phone: PHONE, code: sender.lastCodeFor(PHONE) }),
    });
    const token = ((await verified.res.json()) as { token: string }).token;
    const deleted = await order("/v1/me", {
      method: "DELETE",
      headers: { authorization: `Bearer ${token}` },
    });

    for (const path of [issued, verified, deleted]) {
      expect({ status: path.status, key: path.key, first: path.first }).toEqual({
        status: 200,
        key: [`otp|${PHONE}`],
        first: true,
      });
    }
  });
});

describe("codes left by the previous server", () => {
  it("verifies only the newest code: one left live under a used newer code is dead", async () => {
    // Earlier servers consumed only the code they verified, leaving an older live code behind.
    await post("/v1/auth/otp/request", { phone: PHONE });
    const older = sender.lastCodeFor(PHONE)!;
    await post("/v1/auth/otp/request", { phone: PHONE });
    await db.execute(sql`update otp_codes set consumed_at = now()
      where id = (select id from otp_codes order by created_at desc limit 1)`);

    expect((await post("/v1/auth/otp/verify", { phone: PHONE, code: older })).status).toBe(401);
  });
});

describe("global bound on sends", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("stops sending to any phone once the hour's sends reach the bound, still answering 200", async () => {
    // This hour has room for exactly one more send.
    await db.insert(otpSendCounts).values({
      hour: sql`date_trunc('hour', now())`,
      sends: OTP_GLOBAL_MAX_PER_HOUR - 1,
    });
    const logged = vi.spyOn(console, "error").mockImplementation(() => {});

    expect((await post("/v1/auth/otp/request", { phone: "+5215500000001" })).status).toBe(200);
    const blocked = await post("/v1/auth/otp/request", { phone: "+5215500000002" });
    expect(blocked.status).toBe(200);
    expect(await json(blocked)).toEqual({ ok: true });

    expect(sender.sent.map((s) => s.phone)).toEqual(["+5215500000001"]);
    expect(await db.select().from(otpCodes)).toHaveLength(1);
    expect(logged).toHaveBeenCalledOnce();
    expect(String(logged.mock.calls[0]![0])).not.toContain("+5215500000002");
  });

  it("is not reset by deleting an account", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const verify = await post("/v1/auth/otp/verify", { phone: PHONE, code: sender.lastCodeFor(PHONE)! });
    const token = (await json(verify)).token as string;
    await app.request("/v1/me", { method: "DELETE", headers: { authorization: `Bearer ${token}` } });

    const [hour] = await db.select().from(otpSendCounts);
    expect(hour!.sends).toBe(1);
  });

  it("drops sign-in codes more than a day old", async () => {
    await db.insert(otpCodes).values({
      phone: "+5215500000009",
      codeHash: "d".repeat(64),
      expiresAt: new Date(Date.now() - 2 * 86_400_000),
      createdAt: new Date(Date.now() - 2 * 86_400_000),
    });
    await post("/v1/auth/otp/request", { phone: PHONE });
    const phones = (await db.select().from(otpCodes)).map((r) => r.phone);
    expect(phones).toEqual([PHONE]);
  });
});

describe("device ids at sign-in", () => {
  const DEVICE = "44444444-5555-4666-8777-888888888888";
  const OTHER_PHONE = "+5215522223333";

  async function signIn(phone: string, deviceId?: string) {
    await post("/v1/auth/otp/request", { phone });
    return post("/v1/auth/otp/verify", { phone, code: sender.lastCodeFor(phone)!, deviceId });
  }

  it("a returning account cannot take a device another account holds", async () => {
    const owner = (await json(await signIn(PHONE, DEVICE))).driver.id as string;
    await signIn(OTHER_PHONE); // an account of its own, no device
    const res = await signIn(OTHER_PHONE, DEVICE);
    expect(res.status).toBe(200);

    const [device] = await db.select().from(devices).where(sql`device_id = ${DEVICE}`);
    expect(device!.driverId).toBe(owner);
    const [other] = await db.select().from(drivers).where(sql`phone = ${OTHER_PHONE}`);
    expect(other!.anonymousDeviceId).toBeNull();
  });

  it("a new account on a device another account holds signs in without taking it", async () => {
    const owner = (await json(await signIn(PHONE, DEVICE))).driver.id as string;
    const res = await signIn(OTHER_PHONE, DEVICE);
    expect(res.status).toBe(200);

    const [device] = await db.select().from(devices).where(sql`device_id = ${DEVICE}`);
    expect(device!.driverId).toBe(owner);
    const [other] = await db.select().from(drivers).where(sql`phone = ${OTHER_PHONE}`);
    expect(other!.anonymousDeviceId).toBeNull();
  });
});

describe("session auth + /v1/me", () => {
  async function login(phone = PHONE): Promise<string> {
    await post("/v1/auth/otp/request", { phone });
    const res = await post("/v1/auth/otp/verify", { phone, code: sender.lastCodeFor(phone)! });
    return (await json(res)).token as string;
  }

  it("401s without a bearer token", async () => {
    const res = await app.request("/v1/me");
    expect(res.status).toBe(401);
  });

  it("401s with an unknown bearer token", async () => {
    const res = await app.request("/v1/me", {
      headers: { authorization: "Bearer deadbeef" },
    });
    expect(res.status).toBe(401);
  });

  it("returns the driver profile for a valid session", async () => {
    const token = await login();
    const res = await app.request("/v1/me", {
      headers: { authorization: `Bearer ${token}` },
    });
    expect(res.status).toBe(200);
    expect((await json(res)).driver).toMatchObject({ phone: PHONE });
  });

  it("PATCH /v1/me updates name, city, and platforms", async () => {
    const token = await login();
    const res = await app.request("/v1/me", {
      method: "PATCH",
      headers: { "content-type": "application/json", authorization: `Bearer ${token}` },
      body: JSON.stringify({ name: "Ana", city: "cdmx", platforms: ["uber", "didi"] }),
    });
    expect(res.status).toBe(200);
    const body = await json(res);
    expect(body.driver).toMatchObject({
      name: "Ana",
      city: "cdmx",
      platforms: ["uber", "didi"],
    });
  });

  it("PATCH /v1/me 400s on an empty body", async () => {
    const token = await login();
    const res = await app.request("/v1/me", {
      method: "PATCH",
      headers: { "content-type": "application/json", authorization: `Bearer ${token}` },
      body: JSON.stringify({}),
    });
    expect(res.status).toBe(400);
  });
});

describe("POST /v1/auth/logout", () => {
  it("revokes the session so the token no longer authenticates", async () => {
    await post("/v1/auth/otp/request", { phone: PHONE });
    const verify = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
    });
    const token = (await json(verify)).token as string;

    // Token works before logout.
    const before = await app.request("/v1/me", {
      headers: { authorization: `Bearer ${token}` },
    });
    expect(before.status).toBe(200);

    const logout = await post("/v1/auth/logout", {}, { authorization: `Bearer ${token}` });
    expect(logout.status).toBe(200);

    // Token is dead after logout.
    const after = await app.request("/v1/me", {
      headers: { authorization: `Bearer ${token}` },
    });
    expect(after.status).toBe(401);
  });

  it("401s without a bearer token", async () => {
    const res = await post("/v1/auth/logout", {});
    expect(res.status).toBe(401);
  });
});

describe("DELETE /v1/me (account deletion)", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  async function login(phone = PHONE): Promise<string> {
    await post("/v1/auth/otp/request", { phone });
    const res = await post("/v1/auth/otp/verify", { phone, code: sender.lastCodeFor(phone)! });
    return (await json(res)).token as string;
  }

  it("deletes the driver row and revokes the session", async () => {
    const token = await login();
    expect(await db.select().from(drivers)).toHaveLength(1);

    const del = await app.request("/v1/me", {
      method: "DELETE",
      headers: { authorization: `Bearer ${token}` },
    });
    expect(del.status).toBe(200);
    expect(await json(del)).toEqual({ ok: true });

    // Driver gone, and the session cascade-deleted with it.
    expect(await db.select().from(drivers)).toHaveLength(0);
    const after = await app.request("/v1/me", {
      headers: { authorization: `Bearer ${token}` },
    });
    expect(after.status).toBe(401);
  });

  it("deletes the originals POST /v1/imports stored (createApp shares one storage)", async () => {
    // Keep the real Claude Vision client offline: the parse fails (422), but the original is
    // stored and its imports row written before the parse, which is all this needs.
    vi.spyOn(AnthropicVisionClient.prototype, "callClaudeVision").mockRejectedValue(
      new Error("offline in tests"),
    );
    app = createApp(asDb(db), sender, storage, { imports: true, billing: false, referrals: false, ask: false });
    const token = await login();
    const form = new FormData();
    form.set("platform", "uber");
    form.set("upload_type", "pdf");
    form.append(
      "files",
      new File([new Uint8Array([1, 2, 3, 4])], "report.pdf", { type: "application/pdf" }),
    );
    const upload = await app.request("/v1/imports", {
      method: "POST",
      headers: { authorization: `Bearer ${token}` },
      body: form,
    });
    expect(upload.status).toBe(422);
    expect(storage.keys()).toHaveLength(1);

    const del = await app.request("/v1/me", {
      method: "DELETE",
      headers: { authorization: `Bearer ${token}` },
    });
    expect(del.status).toBe(200);
    expect(storage.keys()).toHaveLength(0);
  });

  it("removes the account's device and sign-in codes; the install can sign in again", async () => {
    const deviceId = "33333333-4444-4555-8666-777777777777"; // valid UUID v4
    await post("/v1/devices/register", { deviceId });
    await post("/v1/auth/otp/request", { phone: PHONE });
    const verify = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
      deviceId,
    });
    const token = (await json(verify)).token as string;

    const del = await app.request("/v1/me", {
      method: "DELETE",
      headers: { authorization: `Bearer ${token}` },
    });
    expect(del.status).toBe(200);

    expect(await db.select().from(devices).where(sql`device_id = ${deviceId}`)).toHaveLength(0);
    expect(await db.select().from(otpCodes)).toHaveLength(0);

    // The same install signs up again: a new account that claims the same device id.
    await post("/v1/auth/otp/request", { phone: PHONE });
    const again = await post("/v1/auth/otp/verify", {
      phone: PHONE,
      code: sender.lastCodeFor(PHONE)!,
      deviceId,
    });
    expect(again.status).toBe(200);
    const [device] = await db.select().from(devices).where(sql`device_id = ${deviceId}`);
    expect(device!.driverId).toBe((await json(again)).driver.id);
  });

  it("401s without a bearer token", async () => {
    const res = await app.request("/v1/me", { method: "DELETE" });
    expect(res.status).toBe(401);
  });
});

describe("POST /v1/devices/register (anonymous-first)", () => {
  it("registers a device with no account and is idempotent", async () => {
    const deviceId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"; // valid UUID v4
    const first = await post("/v1/devices/register", { deviceId });
    expect(first.status).toBe(200);
    const second = await post("/v1/devices/register", { deviceId });
    expect(second.status).toBe(200);

    const rows = await db.select().from(devices);
    expect(rows).toHaveLength(1);
    expect(rows[0]!.driverId).toBeNull(); // anonymous — not yet claimed
  });
});
