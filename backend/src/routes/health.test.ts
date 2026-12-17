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
});
