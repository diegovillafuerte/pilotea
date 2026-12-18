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

describe("0010's repair of 0007 and 0008", () => {
  // Codex final review, Part 1 leftover 13: 0010 looked each foreign key up by name alone, so a constraint of that name
  // on another table made it skip the key. It now looks on the key's own table.
  it("adds each foreign key even where another table has a constraint of that name", async () => {
    const after0006 = journal.entries.findIndex((e) => e.tag.startsWith("0006_")) + 1;
    expect(after0006).toBeGreaterThan(0);
    const client = await migrated(folderWithFirst(after0006));
    const keys = [
      ["premium_grants", "premium_grants_driver_id_drivers_id_fk"],
      ["referral_codes", "referral_codes_driver_id_drivers_id_fk"],
      ["referral_redemptions", "referral_redemptions_code_id_referral_codes_id_fk"],
      ["referral_redemptions", "referral_redemptions_redeemer_driver_id_drivers_id_fk"],
    ] as const;
    await client.exec(
      `create table elsewhere (x integer ${keys.map(([, name]) => `constraint ${name} check (x > 0)`).join(" ")})`,
    );
    await migrate(drizzle(client), { migrationsFolder: migrationsDir });

    for (const [table, name] of keys) {
      const found = await client.query<{ contype: string }>(
        `select contype from pg_constraint where conrelid = '${table}'::regclass and conname = '${name}'`,
      );
      expect({ table, name, kinds: found.rows.map((r) => r.contype) }).toEqual({ table, name, kinds: ["f"] });
    }
    await client.close();
  });
});

describe("parser bundle revision", () => {
  const tag = journal.entries.find((e) => e.tag.endsWith("_parser_bundle_revision"))!.tag;
  const before = journal.entries.findIndex((e) => e.tag === tag);

  it("starts a margin above the highest spec_version left, then rises", async () => {
    // A database from before the revision existed. Its bundles carried the highest spec_version;
    // one that carried 9 was removed since (a rollback), so 7 is the highest left and an app may
    // still hold 9.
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
    expect(await revision()).toBe(1_007);
    await client.query("update parser_configs set active = false where spec_version = 2");
    expect(await revision()).toBe(1_008);
    await client.close();
  });

  it("holds writes to parser_configs from before it reads the highest version", async () => {
    const client = await migrated(folderWithFirst(before));
    const statements = readFileSync(join(migrationsDir, `${tag}.sql`), "utf8").split(
      "--> statement-breakpoint",
    );
    const reads = statements.findIndex((s) => /max\("spec_version"\)/i.test(s));
    expect(reads).toBeGreaterThan(0);
    // drizzle's migrator applies every pending migration in one transaction; so does this.
    await client.transaction(async (tx) => {
      for (const statement of statements.slice(0, reads)) await tx.exec(statement);
      const held = await tx.query<{ mode: string }>(
        `select mode from pg_locks where relation = 'parser_configs'::regclass and granted`,
      );
      // SHARE ROW EXCLUSIVE conflicts with every insert, update, delete and truncate, not reads.
      expect(held.rows.map((r) => r.mode)).toContain("ShareRowExclusiveLock");
      await tx.rollback();
    });
    await client.close();
  });
});

describe("fixture reports' device key", () => {
  it("drops reports whose device is already gone, keeps the rest", async () => {
    const before = journal.entries.findIndex((e) => e.tag.endsWith("_fixture_reports_device_fk"));
    expect(before).toBeGreaterThan(0);
    const client = await migrated(folderWithFirst(before));
    const kept = "11111111-2222-4333-8444-555555555555";
    const gone = "66666666-7777-4888-9999-aaaaaaaaaaaa";
    await client.query(`insert into devices (device_id) values ('${kept}')`);
    await client.query(
      `insert into fixture_reports (device_id, host_package, snapshot)
       values ('${kept}', 'com.ubercab.driver', '{}'), ('${gone}', 'com.ubercab.driver', '{}')`,
    );
    await migrate(drizzle(client), { migrationsFolder: migrationsDir });

    const rows = await client.query<{ device_id: string }>("select device_id from fixture_reports");
    expect(rows.rows.map((r) => r.device_id)).toEqual([kept]);
    await client.close();
  });
});

describe("sign-in sends across the deploy", () => {
  it("counts this hour's codes sent before the counter existed", async () => {
    // A database from before otp_send_counts, deployed partway through an hour that already
    // sent 60 codes.
    const before = journal.entries.findIndex((e) => e.tag === "0011_otp_send_counts");
    const client = await migrated(folderWithFirst(before));
    await client.query(
      `insert into otp_codes (phone, code_hash, expires_at, created_at)
       select '+520000000' || n, repeat('a', 64), now() + interval '10 minutes', now()
         from generate_series(1, 60) n
       union all
       select '+521111111' || n, repeat('b', 64), now(),
              date_trunc('hour', now()) - interval '1 minute'
         from generate_series(1, 5) n`,
    );
    await migrate(drizzle(client), { migrationsFolder: migrationsDir });

    const counts = await client.query<{ sends: number; current: boolean }>(
      "select sends, hour = date_trunc('hour', now()) as current from otp_send_counts",
    );
    expect(counts.rows).toEqual([{ sends: 60, current: true }]);
    await client.close();
  });
});
