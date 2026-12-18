/**
 * Build the currently-active {@link SpecBundle} from `parser_configs` rows (B-033).
 *
 * Semantics:
 *  - `specs` = every `active = true` row's spec (the newest spec_version per package wins on the
 *    client, which sorts by spec_version; we include all active rows so version ranges work).
 *  - `killSwitches` = packages that have row(s) but NO active row → the package is *known* but
 *    deliberately serving no spec right now ("actualizando soporte…"). Flipping a package's rows to
 *    `active = false` is therefore the kill switch.
 *  - `bundleVersion` = `parser_bundle_revision.revision`, which a trigger raises on every change to
 *    `parser_configs` (migration 0013). The client rejects a bundle whose version is ≤ its
 *    last-known-good, so every change, a kill switch or a spec edited in place included, has to
 *    raise it; the highest `spec_version`, the version used before, stays put on both. It starts
 *    1,000 above that highest `spec_version`, above any version an installed app holds.
 */

import { desc } from "drizzle-orm";
import { parserBundleRevision, parserConfigs } from "../db/schema.js";
import type { Database } from "../db/client.js";
import type { SpecBundle, ParserSpecJson } from "./bundle.js";

export async function buildActiveBundle(db: Database): Promise<SpecBundle> {
  // The revision is read before the rows. The trigger raises it in the same transaction as the
  // change, so rows read afterwards are at least as new as the version: a bundle can carry newer
  // content under an older version (the next fetch carries it again under the newer one), never
  // older content under a newer version, which a client would keep and then refuse the fix.
  const [current] = await db.select().from(parserBundleRevision).limit(1);
  if (!current) throw new Error("parser_bundle_revision has no row; run the migrations");

  const rows = await db
    .select()
    .from(parserConfigs)
    .orderBy(desc(parserConfigs.specVersion));

  const activeSpecs: ParserSpecJson[] = [];
  const packagesWithRows = new Set<string>();
  const packagesWithActive = new Set<string>();

  for (const row of rows) {
    packagesWithRows.add(row.targetPackage);
    if (row.active) {
      packagesWithActive.add(row.targetPackage);
      activeSpecs.push(row.spec as ParserSpecJson);
    }
  }

  const killSwitches: Record<string, boolean> = {};
  for (const pkg of packagesWithRows) {
    if (!packagesWithActive.has(pkg)) killSwitches[pkg] = true;
  }

  return {
    bundleVersion: current.revision,
    generatedAt: new Date().toISOString(),
    specs: activeSpecs,
    killSwitches,
  };
}
