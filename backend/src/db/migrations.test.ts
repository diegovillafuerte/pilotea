/**
 * Migration upgrade tests, run through drizzle's own migrator (the code `pnpm db:migrate` runs).
 *
 * That migrator applies only the journal entries whose `when` is later than the latest one the
 * database has recorded. Entries 0007 and 0008 carry earlier `when` values than 0006, so a database
 * that stopped after 0006 or 0007 never applied them; 0010 repairs that. These tests stop a
 * database after every journal entry, migrate it to the end, and compare its schema with a
 * database migrated in one go.
 */

import { describe, it, expect, beforeAll, afterAll } from "vitest";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync, mkdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { migrate } from "drizzle-orm/pglite/migrator";

const here = dirname(fileURLToPath(import.meta.url));
const migrationsDir = join(here, "..", "..", "migrations");

interface JournalEntry {
  idx: number;
  when: number;
  tag: string;
}
interface Journal {
  entries: JournalEntry[];
}

const journal: Journal = JSON.parse(
  readFileSync(join(migrationsDir, "meta", "_journal.json"), "utf8"),
);

/** Entries whose `when` is earlier than an entry before them. Already applied in production. */
const OUT_OF_ORDER = new Set(["0007_lovely_wildside", "0008_parched_hercules"]);

let scratch: string;

beforeAll(() => {
  scratch = mkdtempSync(join(tmpdir(), "kompara-migrations-"));
});

afterAll(() => {
  rmSync(scratch, { recursive: true, force: true });
});

/** A migrations folder holding the journal's first `count` entries. */
function folderWithFirst(count: number): string {
  const dir = join(scratch, `first-${count}`);
  mkdirSync(join(dir, "meta"), { recursive: true });
  const entries = journal.entries.slice(0, count);
  for (const e of entries) cpSync(join(migrationsDir, `${e.tag}.sql`), join(dir, `${e.tag}.sql`));
  writeFileSync(join(dir, "meta", "_journal.json"), JSON.stringify({ ...journal, entries }));
  return dir;
}

/** Tables, columns, constraints, indexes, functions and triggers of the public schema. */
async function schemaOf(client: PGlite): Promise<string[]> {
  const queries = [
    `select 'column ' || table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable
       || ' ' || coalesce(column_default, '') || ' ' || coalesce(character_maximum_length::text, '')
       || ' ' || coalesce(numeric_precision::text, '') || ',' || coalesce(numeric_scale::text, '') as d
       from information_schema.columns where table_schema = 'public'`,
    `select 'constraint ' || conrelid::regclass::text || ' ' || conname || ' ' || pg_get_constraintdef(oid) as d
       from pg_constraint where connamespace = 'public'::regnamespace`,
    `select 'index ' || indexname || ' ' || indexdef as d from pg_indexes where schemaname = 'public'`,
    `select 'function ' || proname || '(' || pg_get_function_identity_arguments(oid) || ')' as d
       from pg_proc where pronamespace = 'public'::regnamespace`,
    `select 'trigger ' || tgrelid::regclass::text || ' ' || tgname as d
       from pg_trigger where not tgisinternal`,
  ];
  const out: string[] = [];
  for (const q of queries) {
    const res = await client.query<{ d: string }>(q);
    out.push(...res.rows.map((r) => r.d));
  }
  return out.sort();
}

async function migrated(...folders: string[]): Promise<PGlite> {
  const client = new PGlite();
  await client.waitReady;
  for (const folder of folders) await migrate(drizzle(client), { migrationsFolder: folder });
  return client;
}

describe("migration journal", () => {
  it("dates every entry after every earlier one, except the two already applied out of order", () => {
    let latest = 0;
    for (const entry of journal.entries) {
      if (!OUT_OF_ORDER.has(entry.tag)) {
        expect({ tag: entry.tag, later: entry.when > latest }).toEqual({ tag: entry.tag, later: true });
      }
      latest = Math.max(latest, entry.when);
    }
  });
});

describe("drizzle migrator upgrades", () => {
  let full: string[];

  beforeAll(async () => {
    const client = await migrated(migrationsDir);
    full = await schemaOf(client);
    await client.close();
  });

  it("a fresh database has the schema's tables", () => {
    expect(full.some((d) => d.startsWith("column app_config.paywall_enabled "))).toBe(true);
    expect(full.some((d) => d.startsWith("column referral_redemptions.code_id "))).toBe(true);
  });

  const stops = journal.entries.slice(0, -1).map((e, i) => [e.tag, i + 1] as const);
  it.each(stops)("a database stopped after %s ends with the full schema", async (_tag, count) => {
    const client = await migrated(folderWithFirst(count), migrationsDir);
    expect(await schemaOf(client)).toEqual(full);
    await client.close();
  });
});

describe("parser bundle revision", () => {
  it("starts at the highest spec_version a database already serves, then rises", async () => {
    // A database from before the revision existed, serving bundleVersion 7 (its highest spec).
    const before = journal.entries.findIndex((e) => e.tag.endsWith("_parser_bundle_revision"));
    expect(before).toBeGreaterThan(0);
    const client = await migrated(folderWithFirst(before));
    await client.query(
      `insert into parser_configs (target_package, version_range, spec_version, spec)
       values ('com.ubercab.driver', '1-', 7, '{}'), ('com.didiglobal.driver', '1-', 2, '{}')`,
    );
    await migrate(drizzle(client), { migrationsFolder: migrationsDir });

    const revision = async () =>
      (await client.query<{ revision: number }>("select revision from parser_bundle_revision")).rows[0]!
        .revision;
    expect(await revision()).toBe(7);
    await client.query("update parser_configs set active = false where spec_version = 2");
    expect(await revision()).toBe(8);
    await client.close();
  });
});
