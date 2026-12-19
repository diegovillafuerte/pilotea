/**
 * GET /health answers 200 only when the database answers a query in time.
 */

import { describe, it, expect, afterEach, vi } from "vitest";
import { healthRoutes } from "./health.js";
import { makeTestDb } from "../test/db.js";

type Db = Parameters<typeof healthRoutes>[0];

describe("GET /health", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("is ok when the database answers", async () => {
    const db = await makeTestDb();
    const res = await healthRoutes(db as unknown as Db).request("/health");
    expect(res.status).toBe(200);
    expect(await res.json()).toMatchObject({ status: "ok", service: "kompara-backend" });
  });

  it("is 503 when the database query fails", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const failing = { execute: async () => Promise.reject(new Error("connection refused")) };
    const res = await healthRoutes(failing as unknown as Db).request("/health");
    expect(res.status).toBe(503);
    expect(await res.json()).toMatchObject({ status: "unavailable" });
  });

  it("is 503 when the database does not answer in time", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const hanging = { execute: () => new Promise(() => {}) };
    const res = await healthRoutes(hanging as unknown as Db, 50).request("/health");
    expect(res.status).toBe(503);
  });

  it("sends no new query while an earlier probe's query is still outstanding", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    let answer: (() => void) | undefined;
    let recovered = false;
    const stalled = {
      execute: vi.fn(() =>
        recovered ? Promise.resolve() : new Promise<void>((resolve) => (answer = resolve)),
      ),
    };
    const routes = healthRoutes(stalled as unknown as Db, 20);
    for (let probe = 0; probe < 3; probe++)
      expect((await routes.request("/health")).status).toBe(503);
    expect(stalled.execute).toHaveBeenCalledTimes(1);

    // The connection recovers and the stalled query ends: the next probe asks again.
    recovered = true;
    answer!();
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect((await routes.request("/health")).status).toBe(200);
    expect(stalled.execute).toHaveBeenCalledTimes(2);
  });
});
