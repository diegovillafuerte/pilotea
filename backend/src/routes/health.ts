import { Hono } from "hono";
import { sql } from "drizzle-orm";
import type { Database } from "../db/client.js";

/** How long the readiness query may take before the instance counts as unavailable. */
const DB_TIMEOUT_MS = 3_000;

/**
 * GET /health — the deploy health check (render.yaml `healthCheckPath`). Answers 200 only when the
 * database answers `select 1` within {@link DB_TIMEOUT_MS}; otherwise 503, so a deploy whose
 * instance cannot reach its database does not take traffic. At most one probe query is outstanding
 * at a time. `timeoutMs` is injectable for tests.
 */
export function healthRoutes(db: Database, timeoutMs = DB_TIMEOUT_MS) {
  const health = new Hono();
  // A stalled connection keeps a query outstanding past the timeout. Probes meanwhile wait on that
  // same query rather than queue more on the shared pool; once it ends, the next probe asks again.
  let outstanding: Promise<unknown> | null = null;
  const ping = () =>
    (outstanding ??= Promise.resolve(db.execute(sql`select 1`)).finally(() => {
      outstanding = null;
    }));

  health.get("/health", async (c) => {
    let timer: NodeJS.Timeout | undefined;
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`no answer in ${timeoutMs} ms`)), timeoutMs);
    });
    try {
      await Promise.race([ping(), timeout]);
    } catch (err) {
      console.error("Health check: database unavailable:", err instanceof Error ? err.message : err);
      return c.json({ status: "unavailable", service: "kompara-backend" }, 503);
    } finally {
      clearTimeout(timer);
    }
    return c.json({ status: "ok", service: "kompara-backend", time: new Date().toISOString() });
  });

  return health;
}
