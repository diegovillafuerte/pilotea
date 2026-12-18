/**
 * WhatsApp OTP request + verification logic.
 *
 * Ported in spirit from the legacy web magic-link flow (src/lib/auth/magic-link.ts):
 * codes are hashed at rest, requests are rate-limited per phone over a trailing
 * window and across every phone per hour (in SQL, no infra dependency), and
 * verification is single-use.
 */

import { and, desc, eq, gt, gte, isNull, lt, or, sql } from "drizzle-orm";
import { drivers, devices, otpCodes, otpSendCounts } from "../db/schema.js";
import type { Database, Queryable } from "../db/client.js";
import type { MessageSender } from "./message-sender.js";
import { createSession } from "./sessions.js";
import {
  OTP_EXPIRY_MINUTES,
  OTP_GLOBAL_MAX_PER_HOUR,
  OTP_MAX_ATTEMPTS,
  OTP_RETENTION_HOURS,
  OTP_RATE_LIMIT_MAX,
  OTP_RATE_LIMIT_WINDOW_MINUTES,
  generateOtpCode,
  hashesEqual,
  sha256Hex,
} from "./tokens.js";

/** Shape returned to the client on a successful verify. */
export interface DriverProfile {
  id: string;
  phone: string;
  name: string | null;
  city: string | null;
  platforms: string[] | null;
  tier: string;
}

export type VerifyResult =
  | { ok: true; token: string; driver: DriverProfile }
  | { ok: false; reason: "invalid_or_expired" };

function profileOf(row: typeof drivers.$inferSelect): DriverProfile {
  return {
    id: row.id,
    phone: row.phone,
    name: row.name,
    city: row.city,
    platforms: row.platforms ?? null,
    tier: row.tier,
  };
}

/**
 * Take the phone's lock for the rest of the transaction. Issuing a code, verifying one and deleting the account take
 * it first, before any row lock, so for one phone they run one after another: a code issued during a verification is
 * not consumed by it, a deletion and a verification never wait on each other's rows, and no code is written while a
 * deletion sweeps the phone's codes.
 */
export async function lockPhone(tx: Queryable, phone: string): Promise<void> {
  await tx.execute(sql`select pg_advisory_xact_lock(hashtext(${`otp|${phone}`}))`);
}

/**
 * Request an OTP for `phone`. Returns whether a code was actually sent; the route always responds
 * 200 regardless, to avoid phone-number enumeration. A code is sent only while both limits have room:
 * - per phone: {@link OTP_RATE_LIMIT_MAX} codes per {@link OTP_RATE_LIMIT_WINDOW_MINUTES}, counted
 *   from `otp_codes`;
 * - across every phone: {@link OTP_GLOBAL_MAX_PER_HOUR} sends per clock hour, counted in
 *   `otp_send_counts`, which account deletion does not touch.
 * The check and the insert run in one transaction holding the phone's lock ({@link lockPhone}), so
 * concurrent requests for a phone cannot all pass the same count. Codes older than {@link OTP_RETENTION_HOURS}
 * are deleted on the way. The message itself is sent after the commit.
 */
export async function requestOtp(
  db: Database,
  sender: MessageSender,
  phone: string,
): Promise<{ rateLimited: boolean }> {
  const code = generateOtpCode();

  const admitted = await db.transaction(async (tx) => {
    await lockPhone(tx, phone);

    const windowStart = new Date(Date.now() - OTP_RATE_LIMIT_WINDOW_MINUTES * 60 * 1000);
    const rows = await tx
      .select({ count: sql<number>`count(*)::int` })
      .from(otpCodes)
      .where(and(eq(otpCodes.phone, phone), gte(otpCodes.createdAt, windowStart)));
    if ((rows[0]?.count ?? 0) >= OTP_RATE_LIMIT_MAX) return false;

    // One row per clock hour; the increment happens only while the hour is under the bound, so an
    // empty RETURNING means the bound is reached.
    const [slot] = await tx
      .insert(otpSendCounts)
      .values({ hour: sql`date_trunc('hour', now())`, sends: 1 })
      .onConflictDoUpdate({
        target: otpSendCounts.hour,
        set: { sends: sql`${otpSendCounts.sends} + 1` },
        setWhere: sql`${otpSendCounts.sends} < ${OTP_GLOBAL_MAX_PER_HOUR}`,
      })
      .returning({ sends: otpSendCounts.sends });
    if (!slot) {
      console.error(`OTP send bound reached: ${OTP_GLOBAL_MAX_PER_HOUR} codes this hour; not sending`);
      return false;
    }

    await tx
      .delete(otpCodes)
      .where(lt(otpCodes.createdAt, new Date(Date.now() - OTP_RETENTION_HOURS * 60 * 60 * 1000)));
    await tx.insert(otpCodes).values({
      phone,
      codeHash: sha256Hex(code),
      expiresAt: new Date(Date.now() + OTP_EXPIRY_MINUTES * 60 * 1000),
    });
    return true;
  });
  if (!admitted) return { rateLimited: true };

  await sender.sendOtp(phone, code);
  return { rateLimited: false };
}

/**
 * Verify `code` for `phone`. On success: finds-or-creates the driver, attaches
 * the anonymous `deviceId` if no other account holds it, mints a 30-day
 * session, and returns the raw token plus the driver profile.
 *
 * Security properties (one transaction holding the phone's lock, {@link lockPhone}, so
 * verifications, code requests and account deletion of a phone run one after another):
 * - Only the phone's newest unexpired code is considered, and only while unused: a code is dead
 *   once a newer one exists or it was used (earlier servers consumed only the code they verified,
 *   so a database they wrote can hold an older live code under a used newer one).
 * - A wrong guess increments `attempts` in SQL; once {@link OTP_MAX_ATTEMPTS} is
 *   hit the code is dead (treated as invalid) to bound brute force.
 * - On success every live code of the phone is consumed, so the code is single
 *   use and an older code cannot take over once a newer one is used.
 */
export async function verifyOtp(
  db: Database,
  phone: string,
  code: string,
  deviceId?: string,
): Promise<VerifyResult> {
  const now = new Date();

  return db.transaction(async (tx): Promise<VerifyResult> => {
    await lockPhone(tx, phone);

    // Newest unexpired challenge for this phone, used or not.
    const [challenge] = await tx
      .select()
      .from(otpCodes)
      .where(and(eq(otpCodes.phone, phone), gt(otpCodes.expiresAt, now)))
      .orderBy(desc(otpCodes.createdAt))
      .limit(1)
      .for("update");

    if (!challenge || challenge.consumedAt || challenge.attempts >= OTP_MAX_ATTEMPTS) {
      return { ok: false, reason: "invalid_or_expired" };
    }

    if (!hashesEqual(challenge.codeHash, sha256Hex(code))) {
      await tx
        .update(otpCodes)
        .set({ attempts: sql`${otpCodes.attempts} + 1` })
        .where(eq(otpCodes.id, challenge.id));
      return { ok: false, reason: "invalid_or_expired" };
    }

    // Correct code: consume it and any older live code of the phone (single use).
    await tx
      .update(otpCodes)
      .set({ consumedAt: now })
      .where(and(eq(otpCodes.phone, phone), isNull(otpCodes.consumedAt)));

    // Find-or-create the driver for this phone.
    const [existing] = await tx.select().from(drivers).where(eq(drivers.phone, phone)).limit(1);
    let driverRow = existing ?? (await tx.insert(drivers).values({ phone }).returning())[0]!;

    // Anonymous → account merge: claim the device and tag the driver, for both new and returning
    // drivers, so a driver who reinstalled and used the app anonymously keeps their local identity.
    // A device another account holds stays with that account.
    if (deviceId && (await claimDevice(tx, driverRow.id, deviceId)) && !driverRow.anonymousDeviceId) {
      const [updated] = await tx
        .update(drivers)
        .set({ anonymousDeviceId: deviceId, updatedAt: now })
        .where(
          and(
            eq(drivers.id, driverRow.id),
            sql`not exists (select 1 from ${drivers} where ${drivers.anonymousDeviceId} = ${deviceId})`,
          ),
        )
        .returning();
      driverRow = updated ?? driverRow;
    }

    const token = await createSession(tx, driverRow.id);
    return { ok: true, token, driver: profileOf(driverRow) };
  });
}

/**
 * Attach an anonymous device to a driver: upsert the device row and point it at the driver, unless
 * another driver already holds it. Returns whether the driver holds the device now. A device id is
 * not proof of possession, so it never moves from one account to another here.
 */
async function claimDevice(db: Queryable, driverId: string, deviceId: string): Promise<boolean> {
  const rows = await db
    .insert(devices)
    .values({ deviceId, driverId, lastSeenAt: new Date() })
    .onConflictDoUpdate({
      target: devices.deviceId,
      set: { driverId, lastSeenAt: new Date() },
      setWhere: or(isNull(devices.driverId), eq(devices.driverId, driverId)),
    })
    .returning({ id: devices.id });
  return rows.length > 0;
}

/**
 * Anonymous-first device registration. Idempotent: re-registering an existing
 * device just bumps `last_seen_at`. No account required.
 */
export async function registerDevice(db: Database, deviceId: string): Promise<void> {
  await db
    .insert(devices)
    .values({ deviceId, lastSeenAt: new Date() })
    .onConflictDoUpdate({ target: devices.deviceId, set: { lastSeenAt: new Date() } });
}
