# Kompara backend

Thin, boring, managed backend for the Kompara Android app. Greenfield service
(per the pivot decision) that ports proven logic from the legacy web app:
consented weekly-aggregate sync, city benchmarks/percentiles, remote
parser-config hosting, and parser-health telemetry. Auth (WhatsApp magic links)
lands in B-042.

## Stack

- **Runtime:** Node 24+ (TypeScript, ESM)
- **HTTP:** [Hono](https://hono.dev/) — small, fully typed
- **DB:** Postgres via [Drizzle ORM](https://orm.drizzle.team/) + the `postgres` driver
  (mirrors the web stack for maximum port reuse)
- **Validation:** zod (`@hono/zod-validator`)
- **Tests:** Vitest + [`@electric-sql/pglite`](https://pglite.dev/) — an in-memory
  Postgres, so DB tests run with **zero infrastructure**
- **Deploy target:** Render (containerless Node service) — config deferred to launch

## Layout

```
backend/
  src/
    index.ts            # server entrypoint (boots Hono on PORT)
    shutdown.ts         # SIGTERM/SIGINT drain: finish in-flight requests, close the pool, exit
    app.ts              # createApp(db) — wires routes; testable factory
    features.ts         # ENABLE_IMPORTS / ENABLE_BILLING / ENABLE_REFERRALS / ENABLE_ASK (all off by default)
    ask/ask.ts          # Ask Kompara: prompt, Claude call, answer validator (route: routes/ask.ts)
    db/
      schema.ts         # Drizzle schema v1
      client.ts         # runtime Postgres client (lazy)
      percentile.test.ts# percentile parity test (acceptance criterion)
    middleware/auth.ts  # real bearer-session auth (B-042)
    routes/             # health, auth, me, devices, aggregates, benchmarks,
                        # parser-configs, telemetry, imports
    imports/            # Claude Vision import pipeline (ported from web MVP):
                        #   parsers/ (uber-pdf, uber/didi/indrive screenshot,
                        #   router), claude.ts (Vision client), utils.ts (sharp
                        #   normalization + completeness), storage.ts
                        #   (StorageAdapter: R2Storage | MemoryStorage), types.ts
    test/db.ts          # pglite test harness: migrate + seed
  migrations/           # drizzle-kit SQL + raw get_percentile() function
  seed/population-stats.ts  # synthetic seed (10 cities + national)
```

## Setup

```bash
pnpm install
cp .env.example .env   # set DATABASE_URL, PORT
```

With `NODE_ENV=production` the server refuses to start rather than run on a
development stand-in. Sign-in needs `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN`,
the approved sender `TWILIO_WHATSAPP_FROM` (Twilio's shared sandbox sender is
refused: it reaches only opted-in testers) and the approved template
`TWILIO_TEMPLATE_SID`; a blank value counts as unset. Storage needs all four
`R2_*` variables. See `.env.example` and `../docs/whatsapp-otp-setup.md`.

## Commands

```bash
pnpm dev          # watch-mode dev server (tsx)
pnpm start        # run the server
pnpm build        # tsc -> dist/
pnpm typecheck    # tsc --noEmit
pnpm test         # vitest (pglite, no DB server needed)
pnpm db:generate  # drizzle-kit generate (schema -> SQL migration)
pnpm db:migrate   # apply migrations to DATABASE_URL
pnpm db:seed      # seed population_stats (needs DATABASE_URL)
pnpm db:seed:specs # seed parser_configs with the launch-day uber+didi bundle (needs DATABASE_URL)
pnpm db:seed:fiscal # seed fiscal_config with the current-year IMSS threshold (B-051; needs DATABASE_URL)
pnpm db:seed:app  # seed app_config with the paywall kill switch ON (B-050; needs DATABASE_URL)
pnpm sign-bundle  # build + sign the active parser-config bundle (DB if DATABASE_URL set, else seed)
```

## Migrations

`migrations/` holds drizzle-kit-generated SQL plus hand-written migrations:
`0001_get_percentile_function.sql` installs the `get_percentile()` plpgsql
function ported verbatim from `docs/technical-design.md` §5.2, and
`0010_repair_skipped_0007_0008.sql` is described below. The test harness
(`src/test/db.ts`) migrates pglite with drizzle's own migrator, the code
`pnpm db:migrate` runs, so the function and schema are exercised exactly as
they ship.

drizzle's migrator applies only the journal entries dated (`when` in
`meta/_journal.json`) after the latest entry the database has recorded in
`drizzle.__drizzle_migrations`. A new migration must therefore be dated after
every earlier one; `src/db/migrations.test.ts` fails otherwise, and it also
stops a database after every entry and checks that migrating it to the end
gives the full schema. Never edit an applied migration or its date. Apply
migrations only with `pnpm db:migrate`: 0011 to 0013 (and 0017's two Ask Kompara counter tables) create their objects
without checking for them first, so running their SQL by hand on a database
that already has them fails.

### 0007 and 0008 (dated before 0006)

`0007_lovely_wildside` (app_config) and `0008_parched_hercules` (referrals,
premium grants, `drivers.premium_until`) are dated before `0006`, so a database
migrated through 0006 or 0007 and upgraded later skipped them. `0010` creates
whatever of theirs is missing and changes nothing where they applied. To check
production, before and after the deploy that carries 0010:

```sql
select id, created_at from drizzle.__drizzle_migrations order by id;
select to_regclass('public.app_config') as app_config,
       to_regclass('public.referral_codes') as referral_codes,
       to_regclass('public.referral_redemptions') as referral_redemptions,
       to_regclass('public.premium_grants') as premium_grants,
       (select count(*) from information_schema.columns
         where table_name = 'drivers' and column_name = 'premium_until') as premium_until;
```

Before: a null table or a `premium_until` of 0 means the database skipped
them. After: every table is present, `premium_until` is 1, and the last row of
`__drizzle_migrations` has the `when` of the newest journal entry.

### Deploy day: the parser bundle version (0013)

Android applies a parser-config bundle only when its `bundleVersion` is above
the one it holds, and it has held whatever production served so far: the
highest `spec_version` at the time, which may be higher than any row left now
if a row was removed or its version lowered. 0013 starts
`parser_bundle_revision` at the highest `spec_version` left plus 1,000. It
locks `parser_configs` against writes until the deploy's migrations commit, so
no change slips in between reading that value and installing the trigger.

Steps 1 and 2 are preconditions: do not merge to the auto-deploying branch
until both are done.

1. Confirm the start-up settings in Render. `kompara-backend` needs all four
   `TWILIO_*` values (the approved WhatsApp sender, with or without its
   `whatsapp:` prefix, never the sandbox's `+14155238886`; an approved `HX…`
   template SID) and all four `R2_*` values (see Setup), plus
   `ANTHROPIC_API_KEY` if `ENABLE_ASK=true` (see `POST /v1/ask`). Render's build runs
   `pnpm db:migrate` before `pnpm start` checks them, so a missing value leaves
   the database migrated and the new instance down (the previous one keeps
   serving).
2. Write down the version apps hold now, the floor step 4 checks against: the
   `bundleVersion` inside the `payload` of `GET /v1/parser-configs/bundle`,
   and `select max(spec_version) from parser_configs;`. Add any higher
   `spec_version` you know was served and later removed (your notes, the
   seed history). Without this number, step 4 cannot tell whether apps will
   accept the new bundles.
3. Make no change to `parser_configs` until the new instance serves traffic:
   the old instance serves `max(spec_version)` and must not reach the new
   start.
4. After the deploy:

   ```sql
   select revision from parser_bundle_revision;
   ```

   It must be above every number from step 2, and `GET
   /v1/parser-configs/bundle` must carry it as `bundleVersion`.
5. If it is not, raise it by hand to a value above them (and below
   2,147,483,647, the app's limit):

   ```sql
   update parser_bundle_revision set revision = <N> where revision < <N>;
   ```

   This changes no spec; every app takes the next bundle it fetches.
6. Once the old instance has stopped, count this hour's sign-in codes again:
   0015 counted them while the old instance could still send.

   ```sql
   insert into otp_send_counts (hour, sends)
   select date_trunc('hour', now()), count(*)::int from otp_codes
   where created_at >= date_trunc('hour', now()) having count(*) > 0
   on conflict (hour) do update set sends = greatest(otp_send_counts.sends, excluded.sends);
   ```

Once apps have fetched a bundle from the new build, roll forward, never back
to a build from before 0013: such a build serves `max(spec_version)`, which
every app holding the new revision refuses, so no parser change or kill switch
reaches them (they keep their last bundle) until a build with 0013 serves
again.

## API (v1)

| Method | Path | Notes |
|---|---|---|
| GET | `/health` | 200 when the database answers `select 1` within 3 s, else 503 (the deploy health check) |
| `/v1/auth/*` | — | WhatsApp OTP auth (request/verify/logout) |
| GET/PATCH | `/v1/me` | current driver profile (bearer required) |
| POST | `/v1/aggregates` | upsert weekly aggregate (bearer required) |
| GET | `/v1/benchmarks?city=&platform=&period=` | population_stats breakpoints |
| GET | `/v1/parser-configs?package=&versionCode=` | active spec rows for a package (legacy list) |
| GET | `/v1/parser-configs/bundle` | active SIGNED OTA bundle (specs + kill switches) — see below |
| POST | `/v1/telemetry` | parser-health counter ingest |
| POST | `/v1/imports` | Claude Vision import (multipart; bearer required). Off unless `ENABLE_IMPORTS=true` |
| POST | `/v1/subscriptions/sync`, `/v1/rtdn` | Play billing sync and notifications. Off unless `ENABLE_BILLING=true` |
| GET | `/v1/referrals/mine` | own referral code + stats (bearer; auto-creates code). Off unless `ENABLE_REFERRALS=true` |
| POST | `/v1/referrals/redeem` | redeem a referral/partner code (bearer) — see below. Off unless `ENABLE_REFERRALS=true` |
| POST | `/v1/admin/partners` | mint a partner code (ADMIN_TOKEN). Off unless `ENABLE_REFERRALS=true` |
| GET | `/v1/admin/partners` | partner attribution export (ADMIN_TOKEN). Off unless `ENABLE_REFERRALS=true` |
| GET | `/v1/config/app` | public: `{ paywallEnabled, askEnabled }`. `paywallEnabled` is the premium kill switch in `app_config` (`true` when the table is empty); `askEnabled` is `ENABLE_ASK === "true"`, from the environment, so the phone hides Ask Kompara when it is off |
| PATCH | `/v1/config/app` | set `paywallEnabled` (ADMIN_TOKEN); answers the same shape as the GET. `askEnabled` is not settable here |
| POST | `/v1/ask` | "Ask Kompara": words an answer from facts the phone computed (`X-Device-Id`) — see below. Off unless `ENABLE_ASK=true` |

The Android 0.3.x app calls none of the routes marked "Off unless": each is
mounted only when its variable is exactly `true` (`src/features.ts`) and
answers 404 otherwise. Request bodies are bounded before any handler parses
them: 64 KiB everywhere, and two 10 MB files plus 1 MB for `/v1/imports`.
Read TD-041 and TD-V4-52 in `techdebt.md` before turning any of them on.

### `POST /v1/imports`

Multipart upload of an Uber weekly PDF or an Uber/DiDi/InDrive screenshot,
parsed via Claude Vision (pipeline ported from the web MVP). Fields:

- `platform` — `uber` \| `didi` \| `indrive`
- `upload_type` — `pdf` \| `screenshot`
- `files[]` — ≤10 MB each, MIME `application/pdf`/`image/png`/`image/jpeg`/`image/webp`
  (DiDi screenshot requires **2** images: earnings screen + tablero)

The original(s) are stored via a `StorageAdapter` (R2 in prod, in-memory in
dev/CI) under `{driverId}/{importId}.{ext}`, parsed, validated (zod), and
upserted into `weekly_aggregates` with `source='imported'`. **Conflict rule —
captured beats imported:** a `weekly_aggregates` row whose `source='captured'`
(live Android capture) is never overwritten by an import; the import still
succeeds and links to the existing row. Imported-over-imported re-imports
overwrite (idempotent re-import of the same week). Returns
`{ import_id, metrics, data_completeness }`, or **422** with a Spanish error
(and `imports.status='failed'`) on a parse failure.

Files are private and processed server-side (distinct from the on-device
parser-config posture used by the Android capture engine). Requires
`ANTHROPIC_API_KEY` and, for durable storage, the `R2_*` env vars — see
`.env.example`. Without those, imports run with an in-memory store and the
real Anthropic call (so a key is still needed for a live call).

Secrets are provided via env only and are never committed.

### `POST /v1/ask` — Ask Kompara (S-025)

The app computes every number; the model only words the answer. The phone
sends the driver's question and the facts it computed; the answer comes back
as a template in which every figure is a `{fact_id}` placeholder, and the
phone substitutes the values, so an answer can only show figures the app
itself shows. The model never calculates, never invents a figure and never
judges a live trip offer. Authenticated with `X-Device-Id` (a registered
device; no account needed). `GET /v1/config/app` carries `askEnabled` so the
phone shows Ask Kompara only when this route is mounted.

Request (anything else is a 400 `{ "error": "invalid_request" }`):

```json
{
  "question": "¿Cómo me fue hoy?",
  "facts": [
    { "id": "hoy.ganancia", "label": "Hoy llevas: lo que pagaron tus viajes, ya restados gasolina y desgaste", "value": "$762" },
    { "id": "hoy.viajes", "label": "Hoy: viajes que tomaste", "value": "6 viajes" }
  ],
  "missing": ["Aún no hay viajes de esta semana"]
}
```

- `question`: 1 to 300 characters after trimming.
- `facts`: 0 to 150; `id` matches `^[a-z][a-z0-9_.]{0,63}$` and is unique;
  `label` 1 to 160 characters; `value` 1 to 60.
- `missing` (optional): up to 20 strings of up to 160 characters, things the
  app has no data for.

The body is bounded at 64 KiB like every route but imports (413 over it). A
request at every bound in ASCII is about 51 KB; one at every bound written
mostly in multi-byte characters can pass 64 KiB.

Response 200: `{ "kind": "answer" | "missing_data" | "out_of_scope", "answer": "Hoy llevas {hoy.ganancia} en {hoy.viajes}." }`.
`answer` is 1 to 500 characters of Mexican Spanish. For `out_of_scope` the
server ignores the model's text and always answers its own line,
`OUT_OF_SCOPE_ANSWER` in `src/ask/ask.ts`: "Puedo contestarte sobre tus viajes,
tus ganancias, tus horas y tus costos, como los registra Kompara." An
`answer` or `missing_data` reply is normalised to NFC (what is checked and
returned) and must hold one invariant: outside its placeholders it is plain
Spanish prose in a fixed alphabet. `validateAskAnswer` checks, in this order:

1. `shape`: a known kind and a string answer of 1 to 500 characters.
2. `charset`: outside well-formed `{...}` placeholders, only the characters of
   `ANSWER_ALPHABET`: `A-Z a-z Á É Í Ó Ú Ü Ñ á é í ó ú ü ñ`, the ASCII space,
   and `. , ; : ! ? ¿ ¡ ( ) "`. So no digits in any script, no other
   whitespace (tab, newline, non-breaking and other Unicode spaces, U+FEFF),
   no format or bidi controls, no dashes or hyphens, no `$ % + - / * = < > ' « »`,
   no emoji, no letters of other alphabets or styled letters, no stray brace.
3. `unknown_placeholder`: every placeholder names a fact id of the request.
4. `placeholder_boundary`: right before each placeholder, the start of the
   text, a space or one of `( ¿ ¡ "`; right after it, the end of the text, a
   space or one of `. , ; : ! ? ) "`; and between two placeholders at least one
   word of two or more letters or exactly `y` or `o` (any case), and not just
   `punto` or `coma`. Otherwise
   substitution can join figures (`{a}{a}` shows "99"), attach a unit
   ("9 h 2 min") or read as a decimal ("9 punto 2").
5. `number_word`: no word of `NUMBER_WORDS` outside placeholders (the
   cardinals from `cero` and `uno` to `trillones`, and quantity words such as
   `medio`, `media`, `doble`, `par`, `docena`, `decena`, `millar`, `cuarto`,
   `tercio`; `un`, `una` and `quincena` are allowed). Words are compared
   lower-cased and without accents.
6. `ungrounded`: an `answer` cites at least one fact by placeholder.

`src/ask/validator-cases.json` holds the word list, the out-of-scope line, the
alphabet and 81 accepted and rejected cases covering every rule. The backend
tests run every case through `validateAskAnswer`; the Android tests read the
same file, so the phone's copy of the check cannot drift.

A reply that fails, a model refusal, a `max_tokens` or other non-`end_turn`
stop, a reply that is not JSON, an upstream error (after the SDK's own
retries) or a call that runs past its 20-second budget answers 503
`{ "error": "unavailable" }`.

The model call (`src/ask/ask.ts`): one request to `ASK_MODEL`, effort `low`,
structured output `{ kind, answer }`, a fixed (cached) system prompt with the
question and facts in the user message, and the server-side refusal fallback
(`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`). The whole
call, every attempt and every retry sleep, has a 20-second budget
(`ASK_BUDGET_MS`; each attempt also times out at 15 s): when it runs out the
SDK request is aborted and the phone gets the 503. The content of a reply is
read only when it stopped at `end_turn`.

Settings, read at start-up when `ENABLE_ASK=true`:

| Variable | Default | |
|---|---|---|
| `ANTHROPIC_API_KEY` | — | Required: the server refuses to start without it (blank counts as unset) |
| `ASK_MODEL` | `claude-opus-5-5` | |
| `ASK_DAILY_CAP` | `20` | Requests per device per calendar day in Mexico City; over it, 429 `{ "error": "daily_limit" }` |
| `ASK_GLOBAL_DAILY_CAP` | `2000` | Requests across every device per day; over it, 503 `{ "error": "unavailable" }` |

A cap that is not a whole number from 1 to 999999999 also stops start-up. Both
caps are checked before the model is called and count each accepted request
(one that passed auth and validation), whether or not the model then answers:
every 503 the model causes (timeout, upstream error, refusal, `max_tokens`,
unparsable or rejected reply) uses one of the device's daily requests and one
of the global ones. The global cap's own 503 counts nothing (the device's count
is given back), and 400, 401 and 429 count nothing.
Each counter is one `INSERT … ON CONFLICT DO UPDATE … WHERE count < cap
RETURNING count`, and both run in one transaction, so concurrent requests
cannot pass a cap and a request the global cap refuses gives its device count
back.

**What is stored and logged.** Only counters: `ask_device_counts` (device id,
Mexico City day, count; rows from before yesterday are deleted on the way,
and a device's rows go with it, so account deletion removes them) and
`ask_global_counts` (day, count; kept as a daily usage record). The question,
the facts and the answer are never stored or logged, not even on errors: each
request logs one JSON line with `"event":"ask"`, its outcome (`answered` with
its kind, `daily_limit`, `global_limit`, `refusal` with its category,
`max_tokens`, `unexpected_stop`, `parse_failed`, `invalid_output` with the
rule that failed, `timeout` with the budget, `upstream_error` with the error
class and status), and the
token usage (input, output, cache read and write, thinking, the model that
served it and whether a fallback did). The SDK client is built with its own
logging capped at `warn` and OpenTelemetry off, so `ANTHROPIC_LOG=debug` or a
tracing setup cannot write the bodies either (the import client is built the
same way). Anthropic receives the question and facts to answer them.

### Referrals & partners (B-056)

Two growth loops over one set of tables (`referral_codes`, `referral_redemptions`,
`premium_grants`) plus a `drivers.premium_until` timestamp:

- **Driver-to-driver referrals.** `GET /v1/referrals/mine` returns the driver's
  code (auto-minted on first call, idempotent) plus `redemptions_count` and
  `premium_days_earned`. `POST /v1/referrals/redeem { code, deviceId }` grants
  **14 days** of premium to BOTH the referrer and the redeemer.
- **Ruta Rentable Partners.** `POST /v1/admin/partners { name }` (ADMIN_TOKEN)
  mints a driver-less `type=partner` code for a driver-influencer; redeeming it
  grants **14 days** to the **redeemer only** (the influencer is paid manually
  off the attribution export). `GET /v1/admin/partners` returns per-code
  redemption counts (last 30 days + all-time) as export-ready JSON.

**Abuse guardrails on redemption** (each returns a specific Spanish error):
unknown code (404), self-referral (400), already redeemed once (409), redeeming
account ≥ 30 days old (403, new-driver requirement), device already used for a
redemption (409, fraud heuristic). The account/device caps are also enforced by
unique constraints so a race can't double-grant.

**Effective tier.** A driver is `premium` iff an entitled Play subscription is
active **OR** `premium_until > now()` (see `effectiveTier` in
`src/subscriptions/status.ts`). `GET /v1/me` returns `premiumUntilMillis` and
re-derives `driver.tier` on every read, so a referral/partner grant unlocks
premium with **no Play purchase** and the denormalized `drivers.tier` column
never blocks entitlement. Grants **stack**: each grant extends `premium_until`
by its days from `max(now, current premium_until)`, so two 14-day grants → 28
days.

K-factor dashboards and partner payout tooling are manual for v1 (the attribution
JSON is the export) — see `techdebt.md`.

### `GET /v1/parser-configs/bundle` — signed OTA parser config (B-033)

Returns the active **signed** parser-config bundle the Android capture engine
fetches so a host-app UI fix or a kill switch reaches drivers in hours, not a
Play release. Response shape:

```json
{ "payload": "<canonical JSON of the bundle>", "signature": "<base64 ECDSA-P256/SHA-256>" }
```

`payload` is the exact JSON string that was signed — the client verifies those
literal bytes against the public key embedded in the app, then parses it (ECDSA
is non-deterministic and JSON re-serialization isn't byte-stable, so we never
re-serialize). The decoded bundle is `{ bundleVersion, generatedAt, specs[],
killSwitches{} }`:

- `specs` — every `active=true` `parser_configs` row's spec.
- `killSwitches` — packages that have row(s) but **no active row**; flipping a
  package's rows to `active=false` is the kill switch (the client drops that
  platform's spec and surfaces a "support updating" state).
- `bundleVersion` — the `parser_bundle_revision` row, which a trigger on
  `parser_configs` raises on every insert, update, delete or truncate
  (migration 0013), so a kill switch or a spec edited in place reaches apps
  too. The client rejects any bundle whose version is ≤ its last-known-good,
  blocking downgrade/replay. Before 0013, bundles carried `max(spec_version)`;
  the revision starts 1,000 above the highest `spec_version` left, so it is
  above any version an installed app holds even if a higher spec was once
  served and later removed or lowered. Confirm it on deploy day (see
  "Deploy day: the parser bundle version" above).

Signing uses an ECDSA **P-256** key (`SHA256withECDSA`) — Ed25519 isn't
available on Android < API 33 and minSdk is 26. The key is resolved by
`src/spec/signing-key.ts`: `SPEC_SIGNING_PRIVATE_KEY` (raw PEM) or
`SPEC_SIGNING_PRIVATE_KEY_PATH` env in prod, else the **committed dev key** at
`keys/dev/` (NOT a secret — see techdebt TD-014 for the KMS/launch plan). The
matching public key is embedded in `android/parsers/.../keys/spec-signing-public.pem`.

Seed the launch-day bundle with `pnpm db:seed:specs`; emit a signed bundle to
stdout or a file with `pnpm sign-bundle [--out file.json]` (the static-hosting
alternative — see TD-015). `pnpm sign-bundle --gen-key` rotates the dev keypair.
