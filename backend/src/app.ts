import { Hono } from "hono";
import { bodyLimit } from "hono/body-limit";
import { HTTPException } from "hono/http-exception";
import { healthRoutes } from "./routes/health.js";
import { authRoutes } from "./routes/auth.js";
import { meRoutes } from "./routes/me.js";
import { devicesRoutes } from "./routes/devices.js";
import { aggregatesRoutes } from "./routes/aggregates.js";
import { benchmarksRoutes } from "./routes/benchmarks.js";
import { parserConfigsRoutes } from "./routes/parser-configs.js";
import { telemetryRoutes } from "./routes/telemetry.js";
import { fixtureReportsRoutes } from "./routes/fixture-reports.js";
import { importsRoutes, MAX_IMPORT_BODY_BYTES } from "./routes/imports.js";
import { subscriptionsRoutes } from "./routes/subscriptions.js";
import { adminRoutes } from "./routes/admin.js";
import { fiscalConfigRoutes } from "./routes/fiscal-config.js";
import { appConfigRoutes } from "./routes/app-config.js";
import { referralRoutes } from "./routes/referrals.js";
import { askRoutes } from "./routes/ask.js";
import { senderFromEnv, type MessageSender } from "./auth/message-sender.js";
import { storageFromEnv, type StorageAdapter } from "./imports/storage.js";
import { featuresFromEnv, type Features } from "./features.js";
import type { Database } from "./db/client.js";

/** Largest request body any route but POST /v1/imports accepts (all of them take small JSON). */
const MAX_BODY_BYTES = 64 * 1024;

/**
 * Build the Hono app against a given Drizzle DB, WhatsApp message sender and
 * object storage. Keeping construction in a factory (rather than at module
 * top-level) lets tests inject an in-memory pglite database, a fake sender and
 * in-memory storage without any global state, real DATABASE_URL, or Twilio/R2
 * credentials.
 *
 * The `sender` defaults to {@link senderFromEnv} (Twilio when configured, else
 * a dev logger), so production wiring stays a one-liner. `storage` likewise
 * defaults to {@link storageFromEnv} (R2 when configured, else in-memory). One
 * instance is shared by the imports router (which stores the originals) and the
 * me router (whose DELETE removes them), so account deletion reaches the same
 * store even on the in-memory dev fallback.
 *
 * `features` (default {@link featuresFromEnv}) mounts the routers the 0.3.x app
 * does not call; each one left off answers 404. Every request body is bounded
 * before a handler parses it: imports get room for their files, every other
 * route {@link MAX_BODY_BYTES}.
 */
export function createApp(
  db: Database,
  sender: MessageSender = senderFromEnv(),
  storage: StorageAdapter = storageFromEnv(),
  features: Features = featuresFromEnv(),
) {
  const app = new Hono();

  const tooLarge = bodyLimit({
    maxSize: MAX_BODY_BYTES,
    onError: (c) => c.json({ error: "Payload too large" }, 413),
  });
  const importTooLarge = bodyLimit({
    maxSize: MAX_IMPORT_BODY_BYTES,
    onError: (c) => c.json({ error: "Payload too large" }, 413),
  });
  app.use("*", (c, next) =>
    features.imports && c.req.path === "/v1/imports" ? importTooLarge(c, next) : tooLarge(c, next),
  );

  app.route("/", healthRoutes(db));
  app.route("/v1/auth", authRoutes(db, sender));
  app.route("/v1", meRoutes(db, storage));
  app.route("/v1", devicesRoutes(db));
  app.route("/v1", aggregatesRoutes(db));
  app.route("/v1", benchmarksRoutes(db));
  app.route("/v1", parserConfigsRoutes(db));
  app.route("/v1", telemetryRoutes(db));
  app.route("/v1", fixtureReportsRoutes(db));
  if (features.imports) {
    app.route("/v1", importsRoutes(db, undefined, storage)); // default Claude Vision client
  }
  if (features.billing) app.route("/v1", subscriptionsRoutes(db));
  app.route("/v1", adminRoutes(db));
  app.route("/v1", fiscalConfigRoutes(db));
  app.route("/v1", appConfigRoutes(db, features.ask)); // tells the phone whether /v1/ask is mounted
  if (features.referrals) app.route("/v1", referralRoutes(db));
  if (features.ask) app.route("/v1", askRoutes(db)); // settings from env; refuses to build without ANTHROPIC_API_KEY

  app.onError((err, c) => {
    if (err instanceof HTTPException) {
      return c.json({ error: err.message }, err.status);
    }
    console.error(err);
    return c.json({ error: "Internal server error" }, 500);
  });

  app.notFound((c) => c.json({ error: "Not found" }, 404));

  return app;
}
