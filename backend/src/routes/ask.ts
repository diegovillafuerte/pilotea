import { Hono } from "hono";
import { HTTPException } from "hono/http-exception";
import { zValidator } from "@hono/zod-validator";
import { z } from "zod";
import { lt, sql, TransactionRollbackError } from "drizzle-orm";
import { askDeviceCounts, askGlobalCounts } from "../db/schema.js";
import { requireDevice } from "../middleware/device-auth.js";
import { AnthropicAskModel, answerQuestion, logAsk, type AskModel } from "../ask/ask.js";
import type { Database } from "../db/client.js";

/**
 * POST /v1/ask — "Ask Kompara" (S-025). Mounted only with ENABLE_ASK=true (see features.ts).
 *
 * Device-authed (X-Device-Id of a registered device; no account needed). The phone sends the
 * driver's question and the facts it computed; the answer comes back as a template whose figures
 * are `{fact_id}` placeholders (see ../ask/ask.ts). Before the model is called, each accepted
 * request is counted against two caps per Mexico City calendar day: ASK_DAILY_CAP per device
 * (default 20; over it, 429 `daily_limit`) and ASK_GLOBAL_DAILY_CAP across devices (default 2000;
 * over it, 503 `unavailable`). Only those counters are stored.
 */

const DEFAULT_MODEL = "claude-opus-5-5";
const DEFAULT_DAILY_CAP = 20;
const DEFAULT_GLOBAL_DAILY_CAP = 2000;

export const FACT_ID_PATTERN = /^[a-z][a-z0-9_.]{0,63}$/;

const askBody = z.strictObject({
  question: z.string().trim().min(1).max(300),
  facts: z
    .array(
      z.strictObject({
        id: z.string().regex(FACT_ID_PATTERN),
        label: z.string().min(1).max(160),
        value: z.string().min(1).max(60),
      }),
    )
    .max(150)
    .refine((facts) => new Set(facts.map((fact) => fact.id)).size === facts.length, {
      message: "Fact ids must be unique",
    }),
  missing: z.array(z.string().max(160)).max(20).optional(),
});

export interface AskSettings {
  model: string;
  dailyCap: number;
  globalDailyCap: number;
}

function cap(env: NodeJS.ProcessEnv, name: string, fallback: number): number {
  const raw = env[name]?.trim();
  if (!raw) return fallback;
  if (!/^[1-9]\d{0,8}$/.test(raw)) throw new Error(`${name} must be a whole number from 1 to 999999999`);
  return Number(raw);
}

/**
 * The route's settings. Read only when ENABLE_ASK=true mounts the route, at start-up: the server
 * refuses to start without ANTHROPIC_API_KEY (blank counts as unset) or with a cap that is not a
 * positive whole number.
 */
export function askSettingsFromEnv(env: NodeJS.ProcessEnv = process.env): AskSettings {
  if (!env.ANTHROPIC_API_KEY?.trim()) {
    throw new Error("ENABLE_ASK=true needs ANTHROPIC_API_KEY");
  }
  return {
    model: env.ASK_MODEL?.trim() || DEFAULT_MODEL,
    dailyCap: cap(env, "ASK_DAILY_CAP", DEFAULT_DAILY_CAP),
    globalDailyCap: cap(env, "ASK_GLOBAL_DAILY_CAP", DEFAULT_GLOBAL_DAILY_CAP),
  };
}

/** The calendar day in Mexico City (fixed UTC−6 since 2022), as YYYY-MM-DD. */
function mexicoCityDay(now: Date): string {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: "America/Mexico_City",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(now);
  const part = (type: string) => parts.find((p) => p.type === type)!.value;
  return `${part("year")}-${part("month")}-${part("day")}`;
}

/** The day before a YYYY-MM-DD day. */
function previousDay(day: string): string {
  const date = new Date(`${day}T00:00:00Z`);
  date.setUTCDate(date.getUTCDate() - 1);
  return date.toISOString().slice(0, 10);
}

/** Postgres' foreign_key_violation (23503); drizzle wraps the driver's error in its own. */
function isForeignKeyViolation(error: unknown): boolean {
  const code = (e: unknown) => (e as { code?: unknown } | null | undefined)?.code;
  return code(error) === "23503" || code((error as { cause?: unknown } | null)?.cause) === "23503";
}

/**
 * Count one request against both caps, or neither. Each counter is one statement that increments
 * only while under its cap and returns the new count (an empty RETURNING means the cap is reached),
 * so concurrent requests cannot pass the same count. Both run in one transaction: a request the
 * global cap refuses gives back its device count. Device rows from before yesterday are deleted
 * first: yesterday's stay, so a request that read the clock just before midnight still finds its
 * day's count after a request of the new day has pruned, instead of starting that day again.
 * A device deleted after the device check (an account deletion) fails the device key: the same
 * 401 as an unregistered device, and nothing is counted.
 */
async function admit(
  db: Database,
  deviceId: string,
  day: string,
  settings: AskSettings,
): Promise<"admitted" | "daily_limit" | "global_limit"> {
  await db.delete(askDeviceCounts).where(lt(askDeviceCounts.day, previousDay(day)));
  try {
    return await db.transaction(async (tx) => {
      const [device] = await tx
        .insert(askDeviceCounts)
        .values({ deviceId, day, count: 1 })
        .onConflictDoUpdate({
          target: [askDeviceCounts.deviceId, askDeviceCounts.day],
          set: { count: sql`${askDeviceCounts.count} + 1` },
          setWhere: sql`${askDeviceCounts.count} < ${settings.dailyCap}`,
        })
        .returning({ count: askDeviceCounts.count });
      if (!device) return "daily_limit";

      const [global] = await tx
        .insert(askGlobalCounts)
        .values({ day, count: 1 })
        .onConflictDoUpdate({
          target: askGlobalCounts.day,
          set: { count: sql`${askGlobalCounts.count} + 1` },
          setWhere: sql`${askGlobalCounts.count} < ${settings.globalDailyCap}`,
        })
        .returning({ count: askGlobalCounts.count });
      if (!global) tx.rollback();
      return "admitted";
    });
  } catch (error) {
    if (error instanceof TransactionRollbackError) return "global_limit";
    if (isForeignKeyViolation(error)) throw new HTTPException(401, { message: "Unregistered device" });
    throw error;
  }
}

export function askRoutes(
  db: Database,
  settings: AskSettings = askSettingsFromEnv(),
  model: AskModel = new AnthropicAskModel(settings.model),
) {
  const app = new Hono();

  app.post(
    "/ask",
    requireDevice(db),
    zValidator("json", askBody, (result, c) => {
      if (!result.success) return c.json({ error: "invalid_request" }, 400);
    }),
    async (c) => {
      const deviceId = c.get("deviceId")!;
      const body = c.req.valid("json");

      const admission = await admit(db, deviceId, mexicoCityDay(new Date()), settings);
      if (admission === "daily_limit") {
        logAsk({ outcome: "daily_limit" });
        return c.json({ error: "daily_limit" }, 429);
      }
      if (admission === "global_limit") {
        logAsk({ outcome: "global_limit", cap: settings.globalDailyCap });
        return c.json({ error: "unavailable" }, 503);
      }

      const answer = await answerQuestion(model, {
        question: body.question,
        facts: body.facts,
        missing: body.missing ?? [],
      });
      if (!answer) return c.json({ error: "unavailable" }, 503);
      return c.json(answer, 200);
    },
  );

  return app;
}
