/**
 * storageFromEnv: R2 when configured; the in-memory store only outside production.
 */

import { describe, it, expect } from "vitest";
import { MemoryStorage, R2Storage, storageFromEnv } from "./storage.js";

const R2 = {
  R2_ENDPOINT: "https://example.r2.cloudflarestorage.com",
  R2_ACCESS_KEY_ID: "id",
  R2_SECRET_ACCESS_KEY: "secret",
  R2_BUCKET_NAME: "bucket",
};

describe("storageFromEnv", () => {
  it("uses R2 when all four variables are set", () => {
    expect(storageFromEnv(R2)).toBeInstanceOf(R2Storage);
    expect(storageFromEnv({ ...R2, NODE_ENV: "production" })).toBeInstanceOf(R2Storage);
  });

  it("falls back to memory outside production", () => {
    expect(storageFromEnv({})).toBeInstanceOf(MemoryStorage);
    expect(storageFromEnv({ NODE_ENV: "test", R2_ENDPOINT: R2.R2_ENDPOINT })).toBeInstanceOf(
      MemoryStorage,
    );
  });

  it("refuses the memory store in production, naming what is missing and no values", () => {
    expect(() => storageFromEnv({ NODE_ENV: "production" })).toThrow(
      /R2_ENDPOINT, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY, R2_BUCKET_NAME/,
    );
    const { R2_BUCKET_NAME: _missing, ...partial } = R2;
    let message = "";
    try {
      storageFromEnv({ ...partial, NODE_ENV: "production" });
    } catch (err) {
      message = (err as Error).message;
    }
    expect(message).toMatch(/R2_BUCKET_NAME/);
    expect(message).not.toMatch(/R2_ENDPOINT|secret/);
  });
});
