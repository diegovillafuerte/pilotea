import { Hono } from "hono";
import { HTTPException } from "hono/http-exception";
import { zValidator } from "@hono/zod-validator";
import { z } from "zod";
import { and, eq, lt, sql } from "drizzle-orm";
import { createHash, timingSafeEqual } from "node:crypto";
import type { AnyPgColumn } from "drizzle-orm/pg-core";
import { telemetryBatches, telemetryCounters } from "../db/schema.js";
import { computeAlerts } from "../telemetry/alerts.js";
import type { Database } from "../db/client.js";

/** Most one upload adds to any count; a phone reads far fewer offers per day. */
const MAX_COUNT_PER_UPLOAD = 10_000;
/** Days a bucket may lie behind the server's UTC day (offline phones) or ahead of it (clock skew). */
const DAYS_BACK = 30;
const DAYS_AHEAD = 1;
/** Postgres `integer`'s maximum: a counter addition stops here rather than overflowing, and a spec
 * version past it is refused. */
const INTEGER_MAX = 2_147_483_647;
const DAY_MS = 24 * 60 * 60 * 1000;

function utcDay(offsetDays: number): string {
  return new Date(Date.now() + offsetDays * DAY_MS).toISOString().slice(0, 10);
}

function isCalendarDay(day: string): boolean {
  const parsed = new Date(`${day}T00:00:00Z`);
  return !Number.isNaN(parsed.getTime()) && parsed.toISOString().slice(0, 10) === day;
}

const count = z.number().int().nonnegative().default(0);

const telemetryInput = z
  .object({
    hostPackage: z.string().min(1).max(255),
    hostVersion: z.string().min(1).max(100),
    specVersion: z.number().int().nonnegative().max(INTEGER_MAX),
    attempts: count,
    successes: count,
    failures: count,
    day: z
      .string()
      .regex(/^\d{4}-\d{2}-\d{2}$/, "day must be YYYY-MM-DD")
      .refine(isCalendarDay, "day must be a calendar date")
      .refine(
        (day) => day >= utcDay(-DAYS_BACK) && day <= utcDay(DAYS_AHEAD),
        `day must be within ${DAYS_BACK} days before and ${DAYS_AHEAD} after today (UTC)`,
      ),
    // Optional idempotency key: an upload whose batch id was already added is not added again.
    batchId: z.string().uuid().optional(),
  })
  .refine((b) => b.successes + b.failures <= b.attempts, {
    message: "successes + failures must not exceed attempts",
  })
  // Android 0.3.0 counts every screen it looks at, offers or not, so a long shift's bucket can pass
  // the cap, and it drops for good a bucket the server refuses. Clamping keeps that bucket, adding
  // no more than the cap lets any upload add, with successes and failures within attempts.
  .transform((b) => {
    const attempts = Math.min(b.attempts, MAX_COUNT_PER_UPLOAD);
    const successes = Math.min(b.successes, attempts);
    return { ...b, attempts, successes, failures: Math.min(b.failures, attempts - successes) };
  });

/** `column + amount`, stopping at {@link INTEGER_MAX}. */
function saturatingAdd(column: AnyPgColumn, amount: number) {
  return sql`least(${column}::bigint + ${amount}, ${INTEGER_MAX})`;
}

/**
 * Build the telemetry router. Ingests parser-health counters and accumulates
 * them per host package × version × spec × day so regressions surface fast.
 *
 * The intake is public, so each upload is bounded: it adds at most
 * {@link MAX_COUNT_PER_UPLOAD} to any count (a larger count is clamped to it),
 * successes plus failures no more than attempts, the spec version within
 * `integer`, and the day within {@link DAYS_BACK} days back and {@link DAYS_AHEAD} ahead.
 * An upload that carries a `batchId` is added once: a retry of a batch already
 * added answers 200 with the stored counter and adds nothing, and a different
 * upload under an id already used answers 409 and adds nothing.
 */
export function telemetryRoutes(db: Database) {
  const app = new Hono();

  // POST /v1/telemetry — accumulate parser-health counters
  app.post("/telemetry", zValidator("json", telemetryInput), async (c) => {
    const body = c.req.valid("json");
    const key = and(
      eq(telemetryCounters.hostPackage, body.hostPackage),
      eq(telemetryCounters.hostVersion, body.hostVersion),
      eq(telemetryCounters.specVersion, body.specVersion),
      eq(telemetryCounters.day, body.day),
    );

    // A batch id names one payload: a retry carries the same counts for the same bucket.
    const payloadHash = createHash("sha256")
      .update(
        JSON.stringify([
          body.hostPackage,
          body.hostVersion,
          body.specVersion,
          body.day,
          body.attempts,
          body.successes,
          body.failures,
        ]),
      )
      .digest("hex");

    const row = await db.transaction(async (tx) => {
      if (body.batchId) {
        // A retry carries its bucket's day, which the window above bounds, so an id older than the
        // window (plus a day of slack each side) can no longer come back.
        await tx
          .delete(telemetryBatches)
          .where(lt(telemetryBatches.createdAt, new Date(Date.now() - (DAYS_BACK + 2) * DAY_MS)));
        const fresh = await tx
          .insert(telemetryBatches)
          .values({ batchId: body.batchId, payloadHash })
          .onConflictDoNothing()
          .returning();
        if (fresh.length === 0) {
          const [batch] = await tx
            .select({ payloadHash: telemetryBatches.payloadHash })
            .from(telemetryBatches)
            .where(eq(telemetryBatches.batchId, body.batchId));
          if (batch?.payloadHash !== payloadHash) return "reused" as const;
          const [existing] = await tx.select().from(telemetryCounters).where(key).limit(1);
          return existing ?? null;
        }
      }

      const [upserted] = await tx
        .insert(telemetryCounters)
        .values({
          hostPackage: body.hostPackage,
          hostVersion: body.hostVersion,
          specVersion: body.specVersion,
          attempts: body.attempts,
          successes: body.successes,
          failures: body.failures,
          day: body.day,
        })
        .onConflictDoUpdate({
          target: [
            telemetryCounters.hostPackage,
            telemetryCounters.hostVersion,
            telemetryCounters.specVersion,
            telemetryCounters.day,
          ],
          set: {
            attempts: saturatingAdd(telemetryCounters.attempts, body.attempts),
            successes: saturatingAdd(telemetryCounters.successes, body.successes),
            failures: saturatingAdd(telemetryCounters.failures, body.failures),
            updatedAt: sql`now()`,
          },
        })
        .returning();
      return upserted ?? null;
    });

    if (row === "reused") {
      return c.json({ error: "Batch id already used for a different upload" }, 409);
    }
    return c.json({ counter: row }, 200);
  });

  // GET /v1/telemetry/alerts — admin-only breakage report. Computes per
  // (host_package, host_version) failure rate over the trailing 48h and flags
  // pairs above the threshold with enough attempts. Guarded by a static admin
  // token in `Authorization: Bearer <ADMIN_TOKEN>` (env), constant-time
  // compared. Intended for an internal dashboard + the cron alert script.
  app.get("/telemetry/alerts", async (c) => {
    requireAdminToken(c.req.header("authorization"));

    const stats = await computeAlerts(db);
    const flagged = stats.filter((s) => s.flagged);
    return c.json({ flagged, stats }, 200);
  });

  return app;
}

/**
 * Validate the admin bearer token against env ADMIN_TOKEN, constant-time. Throws
 * 401 on a missing/malformed header and 403 on a wrong token. A missing
 * ADMIN_TOKEN env disables the endpoint entirely (503) rather than letting it
 * run open.
 */
function requireAdminToken(header: string | undefined): void {
  const expected = process.env.ADMIN_TOKEN;
  if (!expected || expected.length === 0) {
    throw new HTTPException(503, { message: "Alerts endpoint not configured" });
  }
  if (!header || !header.toLowerCase().startsWith("bearer ")) {
    throw new HTTPException(401, { message: "Missing or malformed admin token" });
  }
  const provided = header.slice(7).trim();
  const a = Buffer.from(provided);
  const b = Buffer.from(expected);
  if (a.length !== b.length || !timingSafeEqual(a, b)) {
    throw new HTTPException(403, { message: "Invalid admin token" });
  }
}
