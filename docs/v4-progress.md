# Kompara v4 — the simple launch set: progress

Branch `feat/v4-simple-launch` (integration on `wip/v4-i-integration`), version **0.3.0** (`versionCode` 30;
23–29 are left for the 0.2.x line). The plan is `docs/v4-simple-launch-plan.md`; the design is the v4 kit
(38 frames). This page says what is built, what proves it, what is not built, and how to try it.

**Status (2026-11-09):** every package merged (WP-A rules, WP-B chip, WP-C shell, WP-D Ganancias, WP-E
Comparar and IMSS, WP-F Ajustes and first run) plus the integration sweep. All JVM checks pass
(`verifyReadOnlyCapture assembleDebug testDebugUnitTest lintDebug`). **No device run yet** (TD-V4-05).

## Built, frame by frame

Baselines are reviewed PNGs in `android/ui/src/test/snapshots/v4` (overlay ones in
`android/overlay/src/test/snapshots/v4`), named `<screen>_<frame>_<day|night>_<width>_<fontScale>`. Every
screen frame (P, L, K, M, J) has day and night at 393 dp 1×, day at 1.3× and night at 320 dp 2×, and its test
asserts the frame's contract strings (`_frame-contract.md`) through `V4Contract.assertFrame`, nothing
clipped, and no retired word. `V4ContractTest` fails if any built frame lacks its baselines or native owner.

| Frames | What | Test | Baselines |
|---|---|---|---|
| S1–S5, S7, S9, S10 | the pill: K head, colour, ▲◆▼, rate, /km or /h over neto/bruto; unread; Pon Tu Precio tray | `ReglaTest` (sizes, words, accessible name, tray rules); `MeasuredVerdictChipTest` (overlay placement) | `regla_S*` (17), overlay `placement_S*` |
| S6 | the pill fits a tall offer under navigation | `overlay/.../MeasuredVerdictChipTest.kt` (native) | — |
| S8 | "Semáforo apagado" tab, unchanged from v3 C6 | `overlay/.../ReaderStoppedTabTest.kt` (native) | v3 C6 renders |
| P1–P4 | first run (P2 keeps 0.2.20's four disclosure lines) | `SettingsFramesTest` | `firstrun_P1`–`P4` |
| L1–L8 | Ganancias: Hoy, first day, off, Semana closed and under way, a past day, the offer sheet, Cómo se calculó | `GananciasScreenTest`, `HoyHostLinksTest`, `GananciasStatsTest`, `GananciasViewModelTest`, `DayPresentationTest`, `WeekPresentationTest` | `ganancias_L1`–`L8` |
| K1, K2 | Comparar · Tú, and its first days | `CompararScreenTest`, `TuPresentationTest`, `CompararViewModelTest` | `comparar_K1`, `K2` |
| (no kit frame) | Tu ciudad's one state, "todavía no abre" | `CompararScreenTest` | `comparar_ciudad_*` |
| M1–M4 | IMSS: the month, over the amount, ¿Qué cambia?, incentives | `ImssScreenTest`, `ImssPresentationTest`, `ImssViewModelTest`, `IncentiveSheetTest`, `:metrics` `ImssMonthTest` | `imss_M1`–`M4` |
| J1–J7 | Ajustes, Tu meta y tu mínimo (and the staged bruto switch), Tus costos, Semáforo, Tus datos, Ayuda | `SettingsFramesTest`, `LimitsScreenTest`, `CostsScreenTest`, `SemaforoStateTest`, `LectorViewModelTest` | `ajustes_J1`, `limits_J2`/`J7`, `costs_J3`, `semaforo_J4`, `datos_J5`, `ayuda_J6` |
| V1 | the two notices, "Se apagó el semáforo" and "Tu semana está lista" | `notifications/LaunchNoticesTest.kt` (native); landing: `KomparaShellTest`, `NoticeContractTest` | — |

States the kit does not draw, kept from 0.2.20 and restyled, each with one day baseline: `limits_hour`,
`costs_electric`, `costs_direct`, `semaforo_off`, `semaforo_prepared`, `semaforo_stopped`, `datos_signed-out`,
`datos_erased`, `firstrun_missing`, `firstrun_granted`, `firstrun_battery-first`, `ganancias_stopped`, and the
three tab roots in the shell (`shell_*`).

**A stopped reader.** The launch set has no pause, but below Android 11 the screen-capture service's own
"Detener" (`:ocr`) still stores one. Ganancias (L3's layout) and the Semáforo screen (J4) then say
"Detuviste el semáforo", "Enciéndelo cuando quieras; mientras tanto no leemos tus ofertas." and one button,
"Encender el semáforo", which clears it. No "mañana" anywhere (TD-V4-07).

**Notices.** "Tu semana está lista" opens `week/{monday}`: Semana alone on that week, the shell's back arrow,
no bottom bar. "Se apagó el semáforo" opens Ganancias, which shows the cause. A 0.2.x import reminder still
in the shade opens Ganancias too. The "Resúmenes" channel says "Tu resumen de la semana. Sin montos."

**Review fixes (WP-X).** What the two reviews changed, each with its test:
- Pon Tu Precio: a counter-offer is the smallest whole-peso fare the engine itself rates at the limit
  (`CounterOffers` checks through `judgedRate`, the engine's own rate; `CounterOffersTest` sweeps a grid).
- A day's offer rows show the rate in the unit and basis they were judged in, beside the frozen mark; a basis
  other than the current one follows the rate ("$12.33/km bruto"). The column still names the current choice.
- The offer sheet's "a esa hora": a limit the sentence names (yellow: both), the unit or the basis changed.
- Semana: the car is covered only while the week's running total is at or above the bill (the covering day is
  the first from which it never falls under again); no car bar when the week has no figure; a closed week
  without trips says "No tuviste viajes esa semana."
- IMSS: a block for every app with trips this month or last, or typed incentives ("$0", no pace); M4 keeps the
  month and app it was opened for (saved state); a reaching pace rounds up, a shortfall up to the hundred;
  "Entre las dos" adds the printed amounts and says "juntaste" on a closed month; "No hubo viajes en …".
- First run: a saved page 0.3.0 no longer shows (0.2.20's `SIGNIN`, kept as a retired constant so its saved
  state deserializes) restores as the first page.
- Copy: Tu cuenta's title and its city confirmation ("Tu ciudad cambia a León. Tu meta y tu mínimo siguen en
  …", limits from `ThresholdEditor.summary`), Tus datos' "Qué sale del teléfono" and erase confirmation, the
  never-on Ganancias state without a secondary button, Comparar's per-hour unit and ties, one "desde …" format
  (`Formatters.formatSince`), the reset link and the basis-switch snackbar, "de esos días" on a week's sheet,
  the day sheet's title ("Cómo se calculó · lunes 19 oct").
- Re-recorded: `comparar_K2_*` (4), `limits_hour_day_393_1.0`, and the v3 `privacy_G9_*`/`privacy_profile_*` (4,
  title "Tu cuenta" and the new city confirmation).

**The same checks on any machine (WP-Y).** PR #59's CI check (Linux x86-64, Temurin 21), the first CI run of
these tests, failed 20 that pass on this Mac (Apple silicon, JBR 25), for two measured reasons:
- *How a rendered frame is compared with its baseline.* One rule, `BaselineComparison`
  (`android/test-support/java/mx/kompara/testing/`, a test source directory shared by `:ui` and `:overlay`), in
  premultiplied bytes as `sameAs` compares: both ARGB_8888 and the same size; identical passes; otherwise any
  number of pixels may differ by 1 level of 255, at most 0.1 % of the pixels by more, and no channel of any pixel
  by more than 3. The software rasterizer is not bit-exact across CPUs. On CI's run of 4190ee7, of 220 frames with
  a baseline, 33 were identical and 187 differed, every pixel by 1 or 2 levels, none by 3 or more. One level:
  388,340 pixels in all, on antialiased edges, alpha-blended text and shapes, and whole blended surfaces (a sheet's
  scrim over the night background rounds to (12,12,11) on one CPU and (12,12,12) on the other, half of
  `ganancias_L7_night` and `imss_M3_night`; the first rule's 5 % share rejected exactly those two). Two levels: 393
  pixels in all, in 53 frames, at most 31 in one frame and at most 0.0103 % of one. Layout, text and colours were
  the same. A frame accepted with differences prints one line in the test report (pixels by one level, by more,
  the largest); an identical one prints nothing. `BaselineComparisonTest` pins the rule and one real pair
  (ReglaTest's S1 as the runner and this Mac drew it). Recording is unchanged.
- *Short month and weekday names are the app's own* (`spanishDate`, `ui/format/SpanishDate.kt`): `ene … dic`,
  `lun … dom`, what JDK 25 prints for es-MX. The locale data said "sept" on JDK 21, and Android's ICU data
  differs between releases the same way, so two phones could print the same date two ways. Full names and
  numbers stay with the platform. `SpanishDateTest` fails if main code takes a short or narrow month or weekday
  name (`MMM`, `LLL`, `E`–`EEE`, `eee`, `ccc`, the five-letter narrow forms, `TextStyle.SHORT`/`NARROW`) any
  other way.

The JDK gap itself is TD-V4-10.

## Not built, and why

- **K3, K4** (Tu ciudad open, and its count and button): founder decision 1, sharing averages by app,
  weekday and hour (privacy policy, Play data safety, counsel), then server work. `V4Contract.notBuilt`.
- **J5's second switch**, "Sumar mis promedios a mi ciudad": the same decision. `V4Contract.notBuiltStrings`
  requires it to be absent.
- **P2's third v4 line**: P2 keeps 0.2.20's disclosure word for word (Play prominent disclosure, B-038).
- **After-launch surfaces** (premium, statement import, the share card, referrals, the IMSS PDF): code and
  tests kept, no entry point. How each comes back: TD-V4-01. `V4ContractTest` fails on a launch-set
  `navigate(` to their routes, on any nav deep link, and on the manifest switches being undone.

## Commands

Every shell:

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk" ANDROID_SDK_ROOT="$HOME/Library/Android/sdk"
cd android
```

Checks (CI's order; the definition of done):

```bash
./gradlew verifyReadOnlyCapture assembleDebug testDebugUnitTest lintDebug --console=plain
```

Record v4 baselines for one suite after a reviewed change, then look at each PNG next to its kit frame and
rerun the checks without the flag (`-Pv3.recordScreenshots=true` is the same for the v3 ones):

```bash
./gradlew :ui:testDebugUnitTest --tests '*GananciasScreenTest' -Pv4.recordScreenshots=true --console=plain
```

The side-by-side debug build installs as `mx.kompara.app.v4`, labelled "Kompara v4", next to 0.2.20
(`mx.kompara.app`). Without the property the build is unchanged.

```bash
./gradlew :app:assembleDebug -Pkompara.appIdSuffix=.v4
adb install app/build/outputs/apk/debug/app-debug.apk     # or: ./gradlew :app:installDebug -Pkompara.appIdSuffix=.v4
```

Both apps have their own Accessibility service; with both on, both draw a chip. Turn one off while testing
the other.

Before **any** install on the phone, pull 0.2.20's ledger. It is WAL-mode: pull all three files or recent
rows look missing.

```bash
for f in kompara.db kompara.db-wal kompara.db-shm; do adb exec-out run-as mx.kompara.app cat databases/$f > k.$f; done
```

(Then open `k.kompara.db` with sqlite3; it replays the WAL. Real ledgers and OCR frames never enter the repo.)

## Device checklist (TD-V4-05)

1. The pill on live Uber and DiDi offers: colour, rate and neto/bruto right; the K head on every variant.
2. A DiDi Pon Tu Precio card: the tray ("Desde ◆ $… ▲ $…") sits below "Rechazo permitido" and never covers it.
3. Every tap on an Uber chip reaches Uber.
4. An upgrade over 0.2.20 with a real ledger, through the Room 9 → 10 migration: history, costs and limits
   intact; old offer rows judged NET; a stored pause cleared once; a stored LIGHT/DARK theme ignored.
5. The notices: "Se apagó el semáforo" opens Ganancias with its cause; Monday's "Tu semana está lista" opens
   Semana on that week.
6. Below Android 11, if a phone is at hand: "Detener" on the capture notification, then "Encender el
   semáforo" on Ganancias, then the capture consent again from the Semáforo screen.

**Found on the S25, 2026-11-10 (WP-Z):** a fresh install sits in Samsung's default "Optimizada" battery mode,
and Samsung's freezer froze the process about 6 s after each accessibility event: the reader's 0.8 s loop
stopped for 73 s to 12 min with Uber in front, while the app reported nothing wrong and the first run skipped
its battery page. `ReaderDeviceEnvironment.batteryRestricted` only saw the "Restringida" mode. It now also
answers yes on a Samsung (`OemDetector`, moved to `:data` with `OemProfile`) when the app is not exempt from
battery optimization. So on a Samsung the first run shows its battery page, and with the reader on the
Semáforo screen says "Tu teléfono puede apagar el semáforo" with "Quitar restricción de batería"; the status
reads "Batería con restricciones · aún funciona" once an offer is read. Choosing "Sin restricciones" puts the
app on the exemption list and clears all of it on return (confirmed on the S25: freezer `stop trying to
freeze`). No notice fires for it. Every other maker keeps the restricted-only rule until it is measured, so
there the app still cannot see a pause: TD-V4-11.

**Also found there:** 0.3.0 never asked for `POST_NOTIFICATIONS` (API 33+), so a new install showed
"Notificaciones: Bloqueado" and neither notice could ever arrive; 0.2.20 asked from Hoy's "Avisarme si se
apaga", which the launch set removed. Ganancias now asks (`NotificationPermissionRequest`, from
`GananciasScreen`): the system's own dialog, once per install, the first time the tab shows after the first
run with the reader on (permission given, not off or stopped), on API 33+ and only if not granted. The
stored `notifications_asked` flag keeps it from asking again, a decline included. No screen of its own. With
no Avisos row, a decline cannot be undone inside the app: TD-V4-12.

**Found on the S25, 2026-11-10 (WP-AA):** on 2 of 5 offers, on 0.3.0 and on 0.2.20 alike, the log said
`window reveal` and every frame line said `chip=<rect>`, but the screenshots showed nothing drawn there for
the whole offer. In every such offer no `place` line followed any `show` after the reveal. That is not because
the card stood still: each frame writes new geometry, so a live window re-places on every frame (the
replay of offer 3f3c does, with `rawCardTop` fixed at 626). In those windows the composition and drawing had
stopped. Offer 35d9 shows it best: its rated pill (666 px) was never measured, so it stayed revealed at the
571 px "Leyendo" width. What the code shows is why the claim went wrong. The reveal (`settleWindow`) flips the
window, puts up the reader's mask, logs the reveal and records the presentation. At that moment the plate is
still at its entrance animation's alpha 0 (`ReglaPresence`), and only the window's next frames bring it in. So
any window that stops after the reveal keeps the claim for the whole offer with no ink. Why the window stops
on the phone is **not** established; the code alone cannot settle it.
The controller now checks its claim against the window. A reveal, a new verdict on a visible window and a
hide each set a deadline: the plate's entrance plus 400 ms. Only a pre-draw meets it, and that pre-draw must
draw the current verdict fully present (or nothing, after a hide). A window that misses it is taken down with
`chip hidden reason=UNDRAWN` and its mask; the next frame attaches a fresh one. Presentation history waits for
the drawn plate. The same check stops a window that has stopped drawing from leaving its last chip on screen:
an old verdict over a back-to-back offer, or a chip after the offer leaves. `InvisibleChipReplayTest` replays
3f3c and 35d9 with the window stopped at the reveal, its composition or its traversals, plus both stale
cases. On the next phone run, the `TEMP DIAG window undrawn` line tells which of the two stopped: presence
`false/false` means the plate never got a frame; presence `true/true` with `composed=true` means it was
composed but never drawn again. The replays check the controller's bookkeeping against the window's own
software draw, not what the compositor presents; only a phone screenshot shows a frame reached the screen.
A visible window counts as drawn when `settleWindow` verified that traversal, not when no layout is pending:
the flags-only touch update it makes afterwards requests layout, and a DiDi drag repeats it every frame
(Codex review; a 900 ms drag replay was taken down at 555 ms before this). Also in WP-AA: the notification ask is now recorded from the dialog's answer,
not before it, and a configuration change while the dialog is up does not ask twice. So it is at most
once per answered dialog: a process lost before the answer asks again.

**WP-AB (2026-11-10): the traversal that reveals a window draws the final chip.** The 571 px first measure
is the "Leyendo oferta" plate. Reading attached the window with `VerdictChipState.reading`, and the window's
first traversal measured that plate before the verdict's Showing arrived (6 to 92 ms after Reading in the
phone's lines). The verdict (666 px) then needed later frames: a recomposition, a re-measure, a hide for the
size change, a move and a second reveal. 35d9 was revealed at 571 with the verdict already held and drew
nothing after that. A window stopped there would now show "Leyendo oferta" whole, which is not a verdict, and
the WP-AA check would take it down about 0.5 s later, because the composed plate is not the held verdict.
Two changes make the first composition the final one. A new window waits for the verdict (`if (evaluated)
attach()`); a window already up still swaps to Leyendo in place for a back-to-back offer, so an old verdict
never stays over a new one. And in the overlay's window the plate is present in its first composition
(`MutableTransitionState(visible)` in `MeasuredVerdictChip`), with no 120 ms fade and no 16 dp rise. So
`window drawn … preDraws=1` follows `window reveal` in the same traversal, and the deadline is disarmed there.
Exits, and returns during an exit, still animate; `ReglaPresence`'s own default and its other callers keep
their entrance. Verdict latency is unchanged: before, the verdict also showed only at the second reveal. A
window that stops after its reveal (3f3c, 35d9) now keeps showing the right chip. One that stops before
drawing a later change (a new verdict, a back-to-back Leyendo, a hide) is still replaced. Debug builds now
log each window's life at its detach and probe a window that seems to have stopped (`window life`,
`window stall`; how to read them in TD-V4-13). `InvisibleChipReplayTest` replays 3f3c and 35d9 stopped at
the reveal in three ways (composition, traversals, and frames no longer delivered to the process), a later
verdict and a back-to-back Leyendo on a stopped window, and the probe's lines. The JVM proves the
controller's bookkeeping and the window's own software draw. Only a phone screenshot shows that the reveal's
frame reaches the screen, and only the new lines on the phone can say why windows stop.
Two more fixes came out of that review. First, a crash: `MeasuredVerdictChip` took the display slot's
`single()`, which threw `NoSuchElementException` during measure, on the main thread, once the plate had fully
left. That happens when an Exiting fade (160 ms) ends before Hidden (160 ms after Exiting) takes the window
down; the plate's own removal asks for that measure. It also happens in a window attached while the chip is
leaving (a configuration change). A throw there takes the service's process down. Now an absent plate lays out
1 px and still reports its placement. The controller sees a window that is not the placed size with no plate
present (`chip hidden reason=PLATE_ABSENT`), holds it hidden and pass-through, and takes the reader's mask
down. So it claims no chip until the plate returns at the placed size or the window detaches. Second, a window
that stops before its first reveal used to sit attached and transparent for the whole offer with no line: no
deadline ran before a reveal. The attach now arms the same deadline (entrance plus 400 ms). Only the reveal's
own confirming traversal meets it, and a lapse replaces the window like an undrawn one, with `revealed=false`
in the line. A window attached while the chip is leaving arms none. Replays cover the exit that ends before
Hidden, the window attached while leaving, and a window whose traversals stop at its attach; each failed
before its fix. The draw check stays a plain message (TD-V4-13).

**Found on the S25, 2026-11-10 (WP-AC): an Uber fare printed without decimals got no chip.** An UberX
Exclusivo stayed 15 s on screen; all 17 frames were read cleanly and all 17 were rejected as
`PARSED_CONTRADICTORY` (`grade=3 repairBits=2 provenanceBits=4374 distanceEval=false moneyEval=false`). Uber
printed the fare `$109` (109.00 / 8.6 km = `$12.67/km`), and `UberCardChecksum.money` read a separatorless
amount only as a lost decimal: 1.09. The money identity failed for it, no distance assignment was admissible,
and a contradictory card publishes nothing. Uber drops `.00` on the rate too (`$11/km`, 2026-11-08), which
left that offer's rate unread and its fare unvalidated. The rule now: a separatorless amount is whole units
(`$109` is 109.00, `$11/km` is 11.00); with three or more digits it may instead be a two-decimal amount whose
separator OCR lost (`$17756` is 177.56, REPAIRED with the decimal bit), so the slot has two readings. A whole
amount with thousands separators and no decimals (`1,320`) is one whole reading. No reading of a token without
decimals is "as printed", even a slot's only one (round 2, Codex): every prefix of a whole number's digits is
another whole number, so `$109` read `$10` beside a rate read `$12.6/km` (malformed, unread) published 10.00 in
round 1. Such a reading (`Candidate.noDecimals`, modelled on `hourOnly`) is established only by the money
identity, evaluated with exactly that reading and holding; with the fare, the rate or TOTAL km unread its slot
is withheld as unread and the legs still publish. `solve` enumerates fare and rate with the three distances, so
the identity also chooses between two readings; two readings that both satisfy it are competing values
(contradictory). A validated whole amount is no repair (READ), so the phone's frame is CONSISTENT; two-decimal
amounts keep being published as printed. The legacy path (no TOTAL row) keeps its two-decimal grammar: it has no
arithmetic to choose with, so a whole-peso fare there stays unread (TD-V4-14). On the modern headline `$0` now
reads zero and is no price (it used to compete as unreadable); `$5` reads 5.00 and still competes for the
headline, though it could never be published without the identity. The sanitized phone frame reproduces the
phone's codes on the old code and now reads 109.00, 4 min / 0.8 km, 47 min / 7.8 km, CONSISTENT; through the
pipeline its first frame publishes the payment and the next frames keep it, and the truncated `$10` frame shows
no payment as a session's first frame and leaves 109.00 in place mid-session (`UberWholePesoFareTest`,
`OfferFramePipelineValidationTest`). `UberCardChecksumMoneyTest` runs the solver over 275,899 generated cards
(plausible and adversarial, fixed seed) against an independent oracle: no fare while contradictory; a fare
from a token without decimals (one or two digits, three or more, whole thousands) only with its identity
holding for exactly that reading, and none at all with the rate unread; competing readings always
contradictory. The 190-frame f8aaab8 golden and every corpus test pass unchanged: the repo corpus has no
two-digit rate, and its `$17756`/`$3730` headlines resolve as before. The old and the new reader were also
replayed over 31,611 distinct saved device frames (June to 2026-11-10, kept outside the repository): 31,577
results are identical in every field; the 17 `$109` frames now publish; the 17 `$11/km` frames publish the same
fare and legs and now have the rate read and the identity holding; no frame publishes less. Only another
whole-peso offer on the phone will show the chip appearing for it live, and the `$11/km` rate now validating
its fare.

**WP-AD (2026-11-10): a card Kompara cannot read or trust gets the grey "Sin lectura" chip.** The WP-AC offer
showed nothing for 15 s because no frame of it could be published and, with no session, nothing is drawn. WP-AC
fixed that cause, not the class: a card whose arithmetic contradicts itself or whose route is unread still drew
no chip, so the driver could not tell an unknown card format from Kompara being off. The founder decided
(2026-11-10) that such a card gets the grey unread pill once it has been on screen for a couple of seconds. The
rule (`UnreadCardNotice`, one holder for the current host, all numbers from `CardPresenceTracker`): a frame is
*unread* when a card signature is on screen, the frame parsed a card with host geometry for a host the reader may
read, published nothing, and no session is present. Three unread frames with no signature-free frame between
them, spanning 1,800 ms, start the notice: the third frame at the S25's 0.9 s cadence, the fourth at 0.85 s. A
signature frame that is not unread (no card selected, no geometry) neither counts nor breaks the run. While it
shows, every unread frame republishes it with that frame's geometry, any other signature frame is the overlay's
heartbeat (`LayoutUncertain`), a signature-free frame soft-hides it (`SIGNATURE_ABSENT`; one under our own chip
never counts as absence), and absence corroborated the way a session's is (three signature-free frames over
1,800 ms, or the frame's own clear absence) hides it (`CONFIRMED_ABSENCE`) and resets the run. 15 s after it
first showed (the parse ceiling) it is retired even with the card still there, and it stays off until absence is
corroborated. A session that reaches its own parse ceiling with the card still there retires it the same way
(decided in WP-AD: otherwise a lookalike that once started a session would get a grey chip 1.8 s after its 15 s), and
since round 5 tells the overlay with `CONFIRMED_ABSENCE` when the notice was still on screen.
A publication ends it silently: the session's `Parsed` takes the window over in place under its own key. A host
change, the end of capture and a reader that may not read reset it; the end of capture's `NOT_VISIBLE` hides it, and
since round 4 a readiness reset sends `CONFIRMED_ABSENCE`.
What it is not: `OfferEvent.Unreadable` carries a card stripped to host geometry, content and fare bounds and
instance evidence (no fare, legs, session, validation or raw values). The overlay's state machine builds the pill
itself (`VerdictChipState.unread` on the driver's preferred unit, the function `RowBackedVerdict` now also uses
for an unread payment) and never calls `evaluate`, so there is no session, ledger row or presentation row, and the
day's history never shows it. Its placement event is identity-unresolved, so taps always pass through, on DiDi
too, and placement evidence treats each of its frames as possibly another card. The frame still reaches neither
the lifecycle classifier nor the ledger bus; `failedOffer` and the fixture recorder are unchanged. Telemetry counts
it as a failed read; that collector reads only the node path's stream, which never carries it. Debug builds: the
`TEMP DIAG frame` line ends with `notice=` (0 none, 1 pending, 2 shown, 3 retired), and rate-limited lines
`offer visibility: UNREAD_NOTICE_SHOWN; frames= spanMs=` and `offer visibility: UNREAD_NOTICE_ENDED; cause=
shownMs=` (cause `PUBLISHED`, `ABSENCE`, `CLEAR_ABSENCE`, `CAP`, `MASKED`, `CAPTURE_END`, `READINESS` or
`SESSION_CEILING`). On the JVM: the
holder's rule (`UnreadCardNoticeTest`); the sanitized `$109` frame with a contradictory TOTAL row, and one with its
trip row unread, through the pipeline (`OfferFramePipelineUnreadNoticeTest`: nothing for two frames, then the
notice on every frame, no lifecycle signal, a readable frame taking over with a normal session, never with a
session present or a host the reader may not read); the state machine; the real controller and Compose window on
the S25 Priority card through the bus (`InvisibleChipReplayTest`: the pill drawn whole at the placed rectangle,
`FOOT` 577,351 to 1044,519 above a card whose top is 605, pass-through, no ledger or presentation row, then the
card's first readable frame, captured under that chip, shows its verdict in the same window); a DiDi notice
pass-through in a slot where a settled offer takes touches; and the notice refreshing both watchdog deadlines like
a parse (`OverlayControllerPlacementTest`). The saved device logs (about 90 offers) say the rule would have fired
once, on the WP-AC offer. Only the phone can show the chip appearing on a real unreadable card, and no normal
offer getting it.

**WP-AD round 2 (Codex): the notice never touches the card it announces, and the cap keeps absence evidence.**
On the tall Pon Tu Precio layout (card from y 423) ordinary placement docks the 168 px pill below DiDi's decline
reservation, across the card's top edge. A notice there masked the card, so the tracker's first-frame rule rejected
every complete frame as `PARSED_CARD_MASKED` and the verdict waited for the 15 s cap. Now `OverlayPositioning.place`
takes the notice's keep-clear rects (its card envelope and card bands, the rectangles that rule tests) and, in every
tier and in the usual order, skips a slot whose rect expanded by the keep-clear distance touches one of them. The
distance is the capture's mask margin (`ScreenReaderState.CHIP_MASK_MARGIN_PX`, now the one constant
`ChipMask.DEFAULT_MARGIN_PX` aliases, so overlay and capture cannot drift) plus the OCR-jitter allowance
(`PlacementEvidence.CEILING_JITTER_DP`, 4 dp): 20 px on the S25. Round 2b added the allowance: the card top is
OCR-derived (on DiDi from the heading) and moves a few px between frames, and a notice edge to edge with it would
blink on a 1 px jitter and could still cost the first readable frame. With no clear slot the result is
`Suppressed(CARD_KEEP_CLEAR)`: the window is taken down before any reveal, no chip rect is reported, and the
decline-reservation waiver trial is not run for a notice. Offers pass no rects, so their placement is the code path
it was; the keep-out never enters `PlacementEvidence`. On the saved S25 layouts, through the real controller: the
notice shows above the card on every Uber layout and on the shorter DiDi cards (the foot slot, or DiDi's top dock),
with 48 px or more of room to the card top (28 px beyond the 20 px distance at the least, on Pon Tu Precio and the
bid card); a replay reads that card's top 11 px higher on the next frames and the notice stays put, and the first
readable frame under it starts its session. The two tall Pon Tu Precio cards (tops 423 and 437) get no notice; their
first readable frame starts its session at once, and their verdicts dock within 20 px of the card top (379,260 to
1044,428 and 433,261 to 1044,429 in the replay harness) by the unchanged ordinary placement. Second finding: retiring at
the cap used to zero the absence count, so a card expiring as the cap fell left the holder retired and the next
unreadable card got no notice for its whole life; the absence already counted now stands.

**WP-AD round 3 (Codex): the keep-clear rule holds on the footprint the capture masks, every notice frame.**
`place()` only judged slots it was asked about again, and nothing forced that: a notice already up kept its footprint
when the card under it changed. Headless Pon Tu Precio (heading and trip row unread) docks the notice at 577,261 to
1044,429 above a card inferred at 726; if the window's composition then stops (TD-V4-13) and the tall Pon Tu Precio
card (from 423) replaces it, `show()` kept the old dock slot (ordinary validity knows no card envelope), no draw
deadline armed, and every settle re-reported the stale rect, so each readable frame was rejected as
`PARSED_CARD_MASKED` until the cap. Now `show()`, on every notice frame and before anything else, tests the footprint
the capture is masking (`ScreenReaderState.overlayChipRect`, authoritative for the next capture) and the window's
current placement (what a later settle could report) with `OverlayPositioning.nearKeepClear`, the same helper and
distance `place()` filters with. Near this frame's card, the window comes down there and then (`NOTICE_NEAR_CARD`),
clearing the chip rect, with no composition, measure or pre-draw involved; a fresh window measures against the new
card and finds a clear slot or none. A settle can only report a placement this check or `place()` has already judged
against the same frame (geometry and keep-clear rects change together, only in `show()`), so it needs no test of its
own; a configuration change detaches before it re-shows. Offers' chips never run the check.

**WP-AD round 3b: the invariant at its source.** A frame the tracker rejects as `PARSED_CARD_MASKED` while there is no
session ends the notice at once (`UnreadCardNotice.Frame.MASKED`): with no session the only mask is the notice's own,
so that rejection means it is in the reader's way, whatever the overlay knew. The pipeline emits
`NoCard(CONFIRMED_ABSENCE)`, so the overlay detaches and clears the chip rect before the next capture; the run starts
over, nothing is retired, and the end line says `cause=MASKED`. The guard only reads `decision.rejection` and only
with no session, so what the tracker decides and what a session does are unchanged; with no notice up it neither
counts toward a run nor breaks one. The readable replacement of round 3 is now ended by this guard on its first
(masked) frame, and an unread replacement by the controller's check. A card read without host geometry is never
rejected as masked (the tracker's mask lives in the card's host geometry): it publishes and ends the notice. What is
left: the capture taken before the controller or the pipeline sees a card change is lost, and the session starts on
the next eligible unmasked capture (on the MediaProjection lane, 300 ms captures with about 450 ms of OCR, a frame
already queued under the old mask is discarded too, by the lane's window check); and a card whose signature lies
under the notice's mask reads as absence and ends the notice after three frames (TD-V4-15).

**WP-AD round 4 (Codex): every end of a notice that was on screen leaves the overlay an event that removes it.** A
readiness reset (the pipeline's stale-token early return, or a host the reader may no longer read) cleared the
holder and emitted nothing, on the assumption that the overlay's readiness flow hides the window. A delayed "Borrar
datos del teléfono" (`forgetHistory()`) invalidates capture tokens only, so that flow never changed: the window and
its mask stayed, a readable replacement was rejected as masked, the holder (now empty) let it pass, and publication
could wait for the overlay's 15 s detach. Both readiness sites now also emit `NoCard(CONFIRMED_ABSENCE)` when the
reset ended a notice that was on screen, for the notice's own host: `currentHost` at the early return (the frame's
host is not resolved yet, and every host change ends the notice through `onCaptureEnd`, so a live notice can only be
the current host's), the frame's host at the other site. If the overlay's gate drops the event, its readiness flow
hides. The other ends already had their event: a publication's `Parsed`, the end of capture's `NOT_VISIBLE`, and
`CONFIRMED_ABSENCE` for absence, the cap and a masked frame. No other path resets the holder: each capture lane
owns one pipeline and its stop runs `onCaptureEnd`, capture ownership allows one lane at a time, and the per-host
session map never drops or replaces the notice, which lives beside it.

**WP-AD round 5 (Codex): the session ceiling's retirement tells the overlay too.** The one end that is not a reset:
when a session reaches its parse ceiling with the card still there, the pipeline retires the notice directly. A
notice can still be on screen then, if that session never published (Codex's sequence: three DiDi frames read
`$40.00` without trip minutes and show the notice; a complete `$300.00` frame starts a session that the outlier guard
holds, so the notice only beats; 15 s pass in OCR timeouts; the next partial frame expires the session). The
retirement cleared the notice before its cap could fire and nothing reached the overlay. Now, when the notice was on
screen, that frame also sends `NoCard(CONFIRMED_ABSENCE)` and the end line says `cause=SESSION_CEILING`; it stays
retired until absence is corroborated. In that held state the notice only beats (`LayoutUncertain`): it is not unread
while a session is present and a masked rejection needs no session, so nothing else is re-emitted; and if the guard's
window later agrees, the session publishes and takes the window over as any publication does. So every end of a
notice that was on screen now leaves the overlay an event that removes it: a publication's `Parsed`, the end of
capture's `NOT_VISIBLE`, or `CONFIRMED_ABSENCE` (absence, the cap, a masked frame, a readiness reset, a session's
parse ceiling).

**WP-AE (2026-11-11): M4 keeps what the driver types; centavos never join the pesos.** From the Codex Astra review
of `ccb581c` (findings B-04, C-03, D-03). `ImssViewModel.editDraft` kept digits only. On the number keyboard that
dropped the "." of `1500.50`, the field's text went back to `1500`, and the next two digits were appended: the field
held `150050` and Guardar saved $150,050. A pasted `$1,800.00` saved $180,000. Now the draft is the field's text as
given, capped at 20 characters, and `IncentiveSheet.amount` decides whether it is an amount: trimmed, past a leading
`MX` and a trailing `MXN`, past one trailing separator (`1500.` mid-typing), read by `carCostDecimal` as the weekly
car cost reads pesos (es-MX grouping `1,800.00`, or a `.` or `,` decimal, a `$` in front), then refused with more
than two decimals (`1.800` could be 1.8 or 1800), rounded HALF_UP to whole pesos, and refused at 10,000,000 or more.
So `1500.50` saves $1,501 and `$1,800.00` saves $1,800. Text that is not an amount (a letter, a minus sign, `1.800`,
`1,80,0`) shows one line, "Escribe el total en pesos, sin centavos.", and Guardar stays off; nothing is repaired
silently. The line is not in the kit, which draws M4 with a valid amount only.

Codex round 1 failed the first version, which still dropped `$` and letters while the driver typed: with `1500.50`
in the field, selecting `1500` and pasting `$180` left the cursor after the point (the `String` overload of
`BasicTextField` keeps the selection it is given), and one Backspace deleted the point, `18050`. Not rewriting the
text closes that class; round 2 passed. Tests: `IncentiveSheetTest` (the table of inputs and the cap),
`ImssViewModelTest` (the keyboard's sequence saves 1,501; a grouped amount saves 1,200), `ImssScreenTest` (the
notice; and through the real field: typed key by key, a paste over the pesos, then Backspace gives `$18.50`). Not
covered: an input method that composes text, and anything on a phone. Open: TD-V4-16.

**WP-AF (2026-11-11): the battery step stays when the driver comes back without lifting the restriction.** (C-02
of the same review.) `OnboardingViewModel.refresh()` finished on every return from battery settings, although it
had just re-read the restriction: a driver who opened the settings and came back without choosing anything
completed first run with the reader still exposed to Samsung's freezer, the pause WP-Z's step exists for. Now a
return finishes only when the restriction is gone. Otherwise P4 stays and its error line says "Aún falta elegir
«Sin restricciones». Puedes intentarlo otra vez.", as the screen-capture page already does for its own missing
permission. "Ahora no" and back still leave, in the first run and from the battery-only entry. Tests in
`OnboardingReturnTest`: a restricted return stays, and "Ahora no" then completes first run; a lifted restriction
finishes; a Samsung still not exempt stays and finishes on the second try; the battery-only entry stays and back
exits; a return across process death stays. Codex: PASS. Not changed: what Ganancias says after "Ahora no"
(TD-V4-17).

**WP-AG (2026-11-11): the first day's button opens the driver app that is installed.** (C-05 of the same review.)
L2 always offered "Abrir Uber para probar" and looked up Uber Driver only; a driver with only DiDi got "No
encontramos Uber Driver en este teléfono." The manifest's `<queries>` did not list DiDi either, so on Android 11 and
later the app could not see it. Now `com.didiglobal.driver` is declared in `<queries>` (to resolve its launch
intent; nothing is read from it) and the button follows what is installed: "Abrir Uber para probar" with Uber
Driver (also when DiDi is there too, the drawn case), "Abrir DiDi para probar" with only DiDi Conductor, and no
button with neither, under the headline that already says "Abre tu app de viajes". The choice is made when
Ganancias is shown and again on resume (`HoyHostLinks.rideApp`). Tests: `HoyHostLinksTest` (the choice, the launch,
the toast, and a guard that every ride app's package is in the manifest's `<queries>`), `GananciasScreenTest` (the
DiDi label and the missing button). The L2 baselines are unchanged. Codex: PASS. Not built: two buttons when both
apps are installed (the review's suggestion); the kit draws one. Not covered by a test: the re-check on resume
inside `GananciasScreen`. `docs/launch-runbook.md` still names another package for DiDi; the code and the phone use
`com.didiglobal.driver`.

## 0.3.1 (2026-12-17): the v5 quality round

Version **0.3.1** (`versionCode` 31). Four review-and-fix rounds against the Codex Astra review of `ccb581c` and
two later Codex reviews, merged on `feat/v5-quality`, then a fifth round on `wip/v5-trips` for the third Codex
review's five findings, then a product check on `wip/v5-polish` (six fixes), then three more there: TD-V4-36 (1) and
(2), and one found by the update evidence below. Each rule below is stated as the code has it now. Every fix has a test
that failed before it.
Gate (`verifyReadOnlyCapture assembleDebug assembleRelease testDebugUnitTest lintDebug`): 2,447 unit tests, none
failed or skipped. Evidence is counted on the saved S25 frames and ledgers (numbers only; the frames
never enter the repo). **No phone has run 0.3.1 yet.** Open debt: TD-V4-18 to TD-V4-36.

**Reading fares and distances**
- *DiDi whole km.* A km token of two or more digits with no separator has two readings, as printed and with the
  point put back; a reading counts only at 5 to 110 km/h over the row's own minutes. One plausible reading wins;
  both, neither, or unread minutes withhold the distance (no chip; the grey "Sin lectura" notice if no session
  exists). Why: 0.2.20 read `29 min (30 km)` as 3 km and painted it green. Evidence: 4,870 real DiDi legs with a
  separator run 6.6 to 43.2 km/h (0 at 5–6, 217 at 6–8, 1,016 at 8–11, 2,431 at 11–20, 1,195 at 20–50, 0 at
  50–110); of 107 separator-less rows (all June) 104 read as printed. Accepted trade: a lost point on a 6–11 km/h
  leg (25% of real legs) is now withheld where the old rule restored it; 2 such frames in about 7,000.
- *DiDi fare.* The "Aceptar $X" amount and the headline (the tallest standalone amount above the first leg, in the
  card's own column: it must overlap the first leg or the button) must agree when both are read; otherwise the
  frame has no fare. A single reading is the fare. Amounts below the first leg (Pon Tu Precio's counter prices)
  are never the headline. Fare supplements ("de tarifa base dinámica", "de tarifa Más Rápido", "adicionales",
  bonuses, "+" amounts) are decided by their visual row, also when OCR splits the row into boxes, and are never
  the fare or its drawn position, though they still mark a card. Evidence (11,945 deduplicated DiDi frames, 3,250
  card frames): of about 1,510 frames with both readings, 3 disagree, all carousel transitions; the column rule
  changes 18 June frames, none to a different fare; supplements sit on 730, 36 and 150 frames, and keeping them as
  card evidence removes 9 mid-offer chip hides and 3 split sessions in 6 offers. Only 58 of 1,276 standard-card
  frames print a button amount (13 have both readings), so standard cards are rarely cross-checked; on 123
  offers the first fare shown matched the offer's most common fare every time.
- *A card that contradicts itself.* Once a frame contradicts the held card, its payment and acceptance stay off
  until a frame reads the held trip again (proven by the card's arithmetic where it has one), a replacement is
  confirmed, or the card goes. Two decisions, named apart. The payment (`identityUnresolved`): a route-incomplete
  frame latches on its own when it reads both trip parts differently or, with no trip leg, another fare than the
  one shown; when it reads only one trip part (minutes or km) differently, the same disagreement must repeat on the
  next frame, so a correct chip does not flicker. The acceptance (`acceptanceVetoed`, the only one the lifecycle
  reads): the first readable trip part that contradicts the held trip vetoes the held offer's link at once, and the
  veto holds until the held identity is re-established, which includes one complete, matching reading of the held
  card after a swipe moved it. Why: on the recorded June carousel frames, accepting card
  B right after its first capture (fare withheld, 12.7 km read against A's 8.4 km) booked the declined A at
  $216.85. A frame that reads the held trip leg and the fare shown, and proves them by the card's arithmetic,
  re-establishes the held card when its only doubt is an optional label it lost and it shows no new label or
  replacement vote. Why: on the recorded $109 UberX Exclusivo card, one damaged capture latched the contradiction
  and the clean captures after it, their heading read "UberX", never cleared it, so the $109 and the acceptance
  were lost. This stops payment and links only after a contradiction: an incomplete next card that contradicts
  nothing still keeps the held payment. Cost: a misread first frame keeps its wrong chip for about 1.7 s and its
  ledger row; a one-frame misread of the held card's own trip part right before a real acceptance, with no clean
  frame after it, now links no offer. Evidence: a replay of 33,319 saved frames through the real pipeline and
  ledger publishes 8,225 frames; the earlier round changed 3, each from a held card's payment to none on another
  card's frame. This round changes no published frame, lifecycle signal or ledger row. Of 334 sessions, 3 end on a
  published frame that disagrees in a trip part, all three another card already latched; one frame of one session
  (a two-frame misread of the same card) is vetoed one capture earlier than its payment latch, and no session ends
  vetoed that did not before.
- *Parse ceiling.* A complete card seen after 15 s without a complete parse starts a new session, whatever
  happened in between. The longest real offer lasted 17.8 s (5 of 58 Uber sessions reached 15 s; 0 of 16 DiDi).
- *Exact limits.* Limits are compared with the cost kept as a fraction (`exactCostPerKm`, cross-multiplied, no
  division), and the rate shown comes from the same amount the verdict judged. `formatJudgedRate` prints a figure
  inside its colour's band: half-up, rounded down if that would print the limit it is under, with cents when whole
  pesos would leave the band. Why: $217 / 40 km / 62 min at the typical cost is exactly $100/h and was red.
  Teaching examples (limits editor, first day, onboarding) still use the decimal cost (TD-V4-27).
- *Chip at large text.* Both plates are placed at the driver's text size first; only if that placement is
  suppressed (too wide or too tall) are the kit's 1.3× and then 1× pills tried. At 2× the plain pill is 337 dp; a
  360 dp phone holds 336. On DiDi this shrinks the chip before giving up the "Rechazo permitido" reservation.

**Trips and income**
- *Stacked requests.* A card that came over a trip screen read within the last 5 watched seconds links nothing:
  the offer is "Sin confirmar" and the running trip stays open, because accepting and declining both return to that
  trip screen. A screen watched over 5 s with no trip marker is not a trip screen, so a card taken over it is a new
  trip and the older one becomes END_UNOBSERVED (its money, no end time, "La tomaste", cancellable by hand). A
  screen never read since the reader started stays unknown: unconfirmed with a trip open, linked without. Time
  with no frames does not count as watched. A card the reader recognises but never publishes still fixes what was
  under it. The screen travels with the time it was read: one read before the current shift began says nothing of
  a card in it, which is judged as after a restart. Why: a reader that survived a break of 30 min or more still held
  the old trip screen, the new shift had retired that trip, and the next card taken booked nothing. Evidence: silent-lane frames every 850 ms (p99 924 ms, 22,482 frames); 90 of 93 June card entries came
  within 5 watched seconds of a read marker. A stacked request the driver really took is not booked (TD-V4-18).
- *Uber's accepted screen.* "Agenda de viajes" counts as accepted only with an "Inicio Uber…" or "Destino Uber…"
  line in the same OCR block and never with "DESCONECTARSE", "Más tarde hoy" or "Ver tendencias de ganancias".
  Why: all 17 saved frames with that header (8 clusters) are the idle home sheet, and a declined offer followed by
  it was booked as taken.
- *Shifts.* A new shift starts after 30 min with no event. The first time a process meets a shift, new or begun
  by an older build, every trip still open from before it becomes END_UNOBSERVED (its money, no end time): another
  shift's, or a row with no shift that started before it. So yesterday's open trip takes neither today's
  acceptance, nor its end, nor its cancellation, also right after an update: 0.2.x and 0.3.0 began a shift without
  retiring other apps' trips, and the update could resume inside that shift. A recognised trip screen or a
  confirmed online screen touches the shift at most every 5 min, so a long wait on one screen stays in the shift.
  An open shift's shown hours stop at its last event once 30 min pass without one. An offer still pending from an
  earlier shift is "Sin confirmar" (UNKNOWN) whatever the next shift shows; an idle screen says "Se fue sin tomar" only
  in the offer's own shift. Why: on the saved ledgers 0.3.0 resolved one DiDi offer as not taken 13.5 h after its last
  frame, and 0.2.20 one Uber offer 6.5 days and one DiDi offer 44 h after, each from the next shift's first idle screen.
- *Missing fares.* A trip taken before its fare was read counts as a trip and never as money: no figure instead of
  $0, and "Falta la tarifa de 1 viaje" on Hoy, past days, Semana, Cómo se calculó and the summaries; TalkBack reads
  that day's bar the same way. Semana's car bar is hidden while a fare is missing and the car is not covered.
  Averages, Comparar · Tú and IMSS use read fares only.
- *Around midnight.* An offer seen before midnight and taken after it keeps its status and "Quitar de mi día" on
  the day it was seen ("cuenta para el día siguiente"); its money counts on the trip's start day.
- *Semana* and the Monday summary read the captured week; a dormant statement no longer changes it. Semana opens on
  the week in progress at every visit: the Monday notice opens its finished week, and the arrows choose another, for
  that visit only (kept while that screen lives, never stored). Back on screen (from another app, tab or day), a week
  chosen today is kept if the screen was away less than 5 minutes; after a longer absence, or on a later day, Semana
  is on the week in progress again (TD-V4-36). Why: the choice was stored, so after one notice or arrow every later
  visit opened on a closed week; then a warm return kept it, so Semana could show a past week days later.

**Recovery and health**
- A failed ledger write costs that one signal: the trip-ledger collector and the overlay keep running, and the
  chip paints its judgement unsaved (`UnsavedJudgement`). A ledger that cannot be read still stops the overlay.
- The silent lane stands down after 15 capture attempts in a row with no frame answered (rate limits and skips
  included; idle ticks and secure black frames reset it), then a retained projection or reader-down takes over.
  The projection lane ends after 5 OCR errors or timeouts in a row. On the S25, 0 rate limits in about 35,000
  logged frames, so the bound has never fired there.
- Parse-health telemetry counts the OCR reader, one outcome per thing the driver saw: READ at a session's first
  paid publication, FAILED for a session that ends unpaid, UNREAD for a grey notice whose card ends unread. A
  notice's UNREAD is held per host; a publication within 15 s whose read fare and trip leg do not differ is the
  same card read. Replay: 22 FAILED, 312 READ, 3 UNREAD. Only `_total` rows are uploaded, and each acknowledged
  total is subtracted before the next request.
- Below Android 11 the only lane is screen sharing, and it ends with the process. A bind after a reboot or a killed
  app that finds no capture records the stopped capture when the driver had it running and never stopped it, so
  "Se apagó el semáforo" and the stopped tab over the ride app appear; a new grant clears it. Never granted,
  "Detener", a pause or "No acepto" record nothing; Android 11 and later never take this path. Why: no stop was ever
  seen, so neither signal appeared and offers came with no chip.
- Debug OCR recordings are capped at the newest 1,500 frames (about 2 h of driving) after every frame, erased by
  "Borrar datos del teléfono", and erased at start by a release build.

**Consent and notices**
- The reader reads nothing without a stored yes to the disclosure; while the answer loads the gate is closed. "No
  acepto" stops it even with Android's permission granted and drops frames on their way. A 0.1.x install counts as
  accepted only if it accepted and never refused. An outage notice needs a yes both stored and live, read again
  right before posting; while the live answer loads (a cold start) nothing is posted or taken down. An outage
  recorded while refused is settled then, never announced when the driver later accepts. Ganancias and the
  Semáforo screen offer the disclosure again.
- The notification ask is a tap: Ganancias shows "Activar avisos" with its reason and opens Android's dialog from
  that row. The Semáforo screen shows the same row whenever notices cannot arrive (app or category blocked, never
  granted, or a stored no from 0.2.x) and opens the matching settings page.
- "Borrar datos del teléfono" also cancels summaries already in the shade, under the delivery lock. It also turns off
  "Enviar conteos de lectura" without saying so (TD-V4-33).
- Summaries wait only for evidence live in the current shift: a pending offer whose last frame, or an open trip whose
  own or its shift's last event, is under 30 min old. Why: DiDi's last offer of each shift stays pending (TD-065), so
  "Tu semana está lista" almost never came for a DiDi driver.
- MainActivity keeps only a notice's own action and URI from its launch intent; no app data leaves by cloud backup
  or device transfer.

**Screens**
- Ganancias, Ajustes and the Semáforo screen share one screen-sharing condition; when it is missing Ganancias says
  "Semáforo apagado · falta otro permiso" with "Continuar".
- With the battery restricted before any read, Ganancias says "Batería con restricciones · puede apagar el
  semáforo" with "Que no se vuelva a apagar" under its main button, and Ajustes says "Preparado · batería con
  restricciones" (closes TD-V4-17).
- The first day's example chip moves under its "Ejemplo" label at any text size above 1×; centred, it covered the
  label from about 1.2×.
- With the reader off, "Ver mis ganancias" sits above L3's buttons and opens Hoy and Semana.
- The first day says a card went unread only on the day it did.
- P2's "Acepto" comes after the whole disclosure at large text; P3 says Kompara never taps buttons before the steps.
- Contrast: chart bars 3.50:1 by day, 3.95:1 by night; offers not taken 6.80 / 7.77; the chip's neto/bruto word at
  full colour. By night a sheet sits on the secondary surface under a 60% scrim: its edge against the dimmed page is
  1.33:1 (1.04:1 before, the most these tokens give); fields and rules inside it take the page colour, and text on it
  stays at 4.5:1 or more. The text field ("Tu nombre") takes them too: 1.24:1 against the sheet, where it took the
  sheet's own colour (1.00:1, its edge 1.08:1) until focused. The day theme is unchanged. Comparar says "últimas 4 semanas, hasta ayer" and "por km" (the kit's K1 still needs the same edit,
  TD-V4-28). Help explains the "Desde ◆ ▲" tray.

**Update evidence (no phone):** the 0.3.0 ledger (S25, 2026-11-11: 25 offers, 0 trips, 7 shifts, schema 10) and the
0.2.20 ledger (2026-11-10: 501 offers, 10 trips, 23 shifts, schema 9) were opened at 0.3.1 through the real database,
migrations and repositories. Every row survives unchanged (offers, trips, shifts, offer presentations, cost versions).
Per-day, per-week and month totals, Comparar · Tú and IMSS equal what 0.3.0 (`238903d`) computes from the same files,
except hours online the next morning: 0.3.0 kept the last open shift running until "now" (15.9 h and 9 h on two days
of the 0.3.0 ledger, 16.4 h and 9 h on the 0.2.20 one), 0.3.1 ends it at its last event (B-10). No 0.3.0 settings
store was saved; the 0.2.20 one reads the same at 0.3.0 and 0.3.1 (limits, metric and basis, the stored disclosure
yes, no pause, the same cost versions), and the reader gate stays closed until that answer loads, then opens with no
new question. Neither ledger holds a captured trip with money (the 10 old trips are LEGACY_UNSPECIFIED) or an open
trip, so the money paths were run on these ledgers only with new signals: the first signals of a new day (an offer
taken, one declined, a trip screen first, a cancellation, each app) book once on the new day, close the old shift at
its last event and change no earlier day; a synthetic open trip from the old shift became END_UNOBSERVED and kept its
day's money once.

**Not yet shown by any phone:** a fast whole-km DiDi trip; a Pon Tu Precio card whose button and headline
disagree; any request during a running trip, taken or declined; a saved frame of Uber's accepted screen; the
15-attempt stand-down; the chip at 2× text; the "Activar avisos" row and the Semáforo way back; a refusal while
the reader is live; Android 10's screen-sharing page from Ganancias; an offer taken after a break of 30 min or more
with the reader alive; an update over 0.3.0 with another app's trip left open; a reboot below Android 11 with screen
sharing on; the Monday notice on a DiDi week; a night sheet on a real screen.

**Late additions (2026-12-17, evening).** Android: the debug recorder keeps its 1,500-file cap without listing the
folder on every frame; "Borrar datos del teléfono" keeps the driver's "Enviar conteos de lectura" choice (account
deletion still turns it off); content that continues under a fixed footer fades at the scroll edge, never over a
field being typed in nor where the footer scrolls with the content, as the disclosure's buttons do (gaps: TD-V4-60);
the projection reader is rebuilt at the display's size after a rotation and reads its first frame at once; an erase
during a reading-count upload sends nothing it erased; CI builds, lints and checks an unsigned release APK, comparing
its values literally. Backend (not deployed): account deletion removes every row tied to the driver, and a
diagnostics report goes with its device; sign-in codes are single use under concurrency, only a phone's newest code
counts, and issuing, verifying and account deletion take one lock per phone; the global send bound counts the codes
the deploy's hour already sent; imports, billing and referrals are off unless configured on; the parser-config
version rises on every change, kill switches included, and starts 1,000 above the highest spec version (confirmed on
deploy day); production refuses development or sandbox sign-in, or development storage; the health check queries the
database, one query at a time; telemetry clamps a bucket above the per-upload cap (as a 0.3.0 phone sends after a
long shift), and a batch id names one payload; production dependency audit is clean. Deploy steps are in
`backend/README.md`. Open: TD-V4-50 to TD-V4-53. Tests: 2,459 Android, 293 backend.

**Seen on an emulator (2026-12-17).** 0.3.1 ran on an Android 16 emulator (API 36, 411 dp wide; F1 also at 360 dp)
with two stand-in host apps under Uber's and DiDi's package names, drawing the sanitized fixture cards (invented
numbers and addresses). It shows the whole chain on a real Android: the accessibility service binds, the silent
screenshots arrive, bundled ML Kit reads them on the device, the parsers, the chip's placement and window, the ledger's
outcomes, the money screens, the outage notice, the screen-sharing fallback, rotation and large text. It does not show
how Uber's and DiDi's real cards read (their fonts, animations, window stacks), Samsung's freezer, S25 timing or Play
policy. Fixed after it, each with a test that failed first:
- *F1, no chip on DiDi at 2× text.* Android first measures a wrap-content window at most 320 dp wide and widens it only
  for a root that says it is too small; the chip's ComposeView never says so, so the 338 dp plate was laid out 320 dp
  wide and never settled. The chip window's root now measures the plate at its own size and says so; a window that
  still gives a plate less room places the format that fits it, else places it again at the next smaller scale,
  instead of showing nothing. On the emulator:
  a chip on Uber, DiDi, Pon Tu Precio and Más Rápido at 1.0, 1.3, 1.6 and 2.0, at 411 and 360 dp.
- *F2, one card, two Hoy rows after the reader was switched off and on.* The silent lane hands the offer it held to its
  next pipeline, which continues that session only for the same host, trip leg and shown fare within 30 s, with no
  card-free frame between. The hand-over carries what the reader had confirmed (fare and pickup) and its recent
  readings, so after a restart a stored value is revised only as it would be over the same pause without one; and it
  survives Settings coming forward before the switch, the way a driver turns the reader off. Not covered: a switch to
  or from screen sharing, a new process (TD-V4-71).
- *F4, the one-app share.* The consent asks for the whole display, which greys out "Share one app" on Android 14+, and
  there Ganancias and the Semáforo dialog say to share the whole screen; older prompts offer no choice and get no such
  line. The dialog speaks of every offer, not only DiDi's (detection and onboarding's page: TD-V4-70).
- *F7* the fuel sheet edits the fuel figures it shows; *F8* after "No acepto" Ganancias and Ajustes say "falta aceptar
  lo que hace Kompara"; *F9* the offer sheet rounds as Cómo se calculó does, each figure on its own, and says so when
  the whole pesos do not add up, so a one-trip day shows the same cost on both; *F10, F11* the limit labels keep apart at 2×, a wrapped Semáforo state keeps off the
  headline, the "$" sits on the digits' baseline, the limit hint clears the selection handle; *F12* the erase dialog
  says it cannot be undone.
Kept: F3, the screen share stays parked after the silent lane returns, as `CaptureOwnership` states, so its recording
indicator stays on (TD-V4-72); F6 (the 30 km card's "Sin lectura"), F13, F14. Open: TD-V4-70 to TD-V4-72.

**Final review fixes (2026-12-17, night).** Codex's last review blocked on one finding: after a reader restart, a
single first reading (a decimal-lost pickup) could overwrite the stored row. Fixed as above, with its three other
Android findings (the Settings path, the whole-screen line on older Android, the window's room for both chip formats)
and four of its leftovers: an upload starting during "Borrar datos del teléfono" reads the queue after the erase; a
rotation within 300 ms of a read frame still rebuilds the projection reader and reads its first image; a debug frame
file the cap cannot delete stays counted; migration 0010 looks each foreign key up on its own table (it is not on
main and has not been deployed). A second review's items are in too: the offer sheet and Cómo se calculó round the
same way (F9 above), the screen-sharing dialog says "tus ofertas", the WhatsApp sender works with or without its
`whatsapp:` prefix, and `backend/README.md`'s Deploy day starts with its two preconditions (the start-up settings,
then the parser version apps hold) and ends rolling forward, with the sign-in recount and journal-only migrations
written down as operator steps. On the emulator, a DiDi card kept one row with its values across the reader switched
off and on, both with DiDi in front and through Settings, and Uber, DiDi and Pon Tu Precio cards drew their chips at
1.0 and 2.0 text. Three of its leftovers followed, each with a test that failed first: "Borrar datos del teléfono"
also ends the reader's live offer sessions and its hand-overs, so a card still up after the erase is a new offer, never
the erased row written back with its old id, time or values; a restarted reader whose first readings are outliers to
the held offer's shows that offer's confirmed values instead of no chip; and the screen-sharing lane compares only the
display's size before its throttle, reading the window list only for a frame it reads. Tests: 2,476 Android unit tests,
none failed or skipped, and 297 backend; the gate above plus `lintRelease` passes.

### Real cards replayed on the emulator (2026-12-17)

The saved full-size captures from the November device runs (606 frames, 47 distinct offers: 32 Uber, 15 DiDi)
were shown full screen on the emulator and read by the final 0.3.1 build through the whole path (capture, text
reading, chip, ledger).

- 46 of 47 offers: the chip's number and colour equal the value worked out from the card, and every "Desde"
  amount is right. Run twice: with the old chip painted out of the picture, and with it left in.
- The 47th is a DiDi card with the other app's floating bubble on its corner. Flattened into one picture it
  shows nothing; with the bubble as its own window, as on the phone, it reads right. Unknown window ownership
  already stops the frame (`OfferFramePipeline`), so no change was made.
- The 11 offers the November builds missed (unread trip leg, whole-peso fare, chip logged but not drawn) are
  all read and drawn.
- Time to chip: median 0.59 s for a fresh offer; 0.9–1.7 s when the previous offer is still open.
- The chip never covered the fare, the legs, the close control, the accept buttons, the counter-prices or the
  decline pill.
- Not covered: live animation, the phone's own speed and battery behaviour, an accepted trip, a trip in
  progress, a DiDi carousel (none was ever captured).

### Device checklist for 0.3.1 (S25)

Pull the ledger (with its `-wal` file) and the debug frames before installing, and again within about 2 h of the
session to audit: debug builds keep only the newest 1,500 frames.

1. Install over 0.3.0. Success: history, limits and costs intact; no new disclosure question; the reader reads.
2. Live Uber and DiDi offers. Success: right colour and rate on every chip; whole-peso Uber fares get a chip.
3. A DiDi offer with a fare supplement line, and a Pon Tu Precio carousel. Success: the chip shows the headline
   fare, never the supplement or the neighbour card's amount, and never covers "Rechazo permitido".
4. A long DiDi trip with whole km (if one comes). Success: no chip, or the right km; never a 10× short trip.
5. Take one offer and decline one. Success: "La tomaste" and "Se fue sin tomar" (DiDi may stay "Sin confirmar",
   TD-065) in Hoy, with the taken fare counted once.
6. A request during a running trip, one declined and one taken, recorded. Success: the declined one adds no money;
   the taken one is "Sin confirmar" (expected until TD-V4-18).
7. Font at 2×. Success: a chip on every offer, the plain pill at the driver's size where it fits.
8. A fresh install: grant Accessibility, go back during "Permiso listo", choose "No acepto", turn Kompara off in
   Accessibility, then accept from Ganancias. Success: no chip while refused, no outage notice at any point.
9. "Activar avisos" on Ganancias, decline, then the Semáforo row. Success: Android's settings page for the app
   opens, and the row leaves once notices are allowed.
10. "Borrar datos del teléfono" with a weekly summary in the shade. Success: the summary goes and does not return.
11. Dark mode, then an offer row on Hoy and "Cómo se calculó". Success: each sheet stands off the dimmed page.
12. Semana, one week back, then close Kompara from recent apps and open it again. Success: the week in progress.
    Then one week back, another app for a minute and back (Success: the week chosen), and for 5 minutes or more and
    back (Success: the week in progress).

## S-026 part 1 (2026-12-18): the driver's fixed expenses

Branch `feat/s026-driver-expenses` (from `feat/v5-quality`, still 0.3.1). Tasks B-092 (storage and the weekly bill) and
B-093 (rows and sheets in Tus costos). Room version 11. No device run yet; no kit frame exists for the new rows and
sheets, so they are built from J3's own components.

**What the driver records.** Three fixed expenses, one entry each: rent or financing ("Renta o crédito"), insurance
("Seguro") and cell phone ("Celular"). An entry is an amount and how often it is paid (cada semana, quincena, mes o año),
both required; then, optional, who is paid and the type of plan: renta or crédito; the insurance's coverage (amplia,
limitada, responsabilidad civil) and whether it covers trips for apps (sí, no, no sé); prepago or plan mensual and the
phone's data (GB, or ilimitados). Provider and plan never stop a save: a name is cut at 40 characters, an unreadable GB
figure is dropped.

**The rules as built.**
- *One bill.* `CostSchedule.billAt(date)` (`data/accounting/Costs.kt`) is the only answer to "what is the weekly bill
  on this date": the entries in force are added a year at a time (amount × 52, 24, 12 or 1 payments,
  `ExpenseVersion.yearly`, exact), divided once by 52 in `MONEY_CONTEXT`, and the earlier weekly amount in force
  ("Renta, crédito o seguro", `car_cost_versions`, unchanged) is added as it is; rounded only when shown. Dividing entry by
  entry left a residue (Codex review): $9,950 a year + $200 a month is $237.50 a week and showed $237; $12,000 a year +
  $300 a month is $300 and a week that earned $300 read "Te faltan $0". Semana (`CarWeek.of`, the bill on the
  week's last elapsed day), the older per-day ledger (`PeriodAccounting`, the bill ÷ 7 for the share card, the IMSS
  PDF and the old month ledger), Ajustes' Tus costos row, Tus costos' total and the debug fixtures all read it.
- *Dated and append-only.* `fixed_expense_versions` has inserts only. A save is dated today (no date to pick); Quitar
  appends a dated removal (and stops any later row of that category). Past weeks keep the bill they had; the week under
  way takes the bill in force on its last elapsed day, as the car amount always has.
- *The earlier amount stays.* Migration 10 → 11 only creates the new table. `car_cost_versions` and its sheet are as they
  were, and a driver who updates has the same bill to the centavo (`V11MigrationTest`). Its row shows in Tus costos only
  for a driver who has something there: an amount in force or scheduled, or the older per-day amounts that sheet offers
  to confirm (`earlierCar`, shared with the sheet).
- *Rates and verdicts.* Nothing about the expenses reaches a rate, a verdict, the chip or a peso figure of the launch
  screens: the offer is judged with the running cost per km alone, and the bill is drawn on Semana's bar. Proven on a real
  database: the same offer gets the same verdict, rate and counter-offers with every expense saved, and the days and the
  week keep their figures (`V4RepositoriesTest`). Semana's "Tuyo" (what the week earned minus the bill, once covered) is
  plan 4.5's design and stays; it is the bar's own split, not a figure that subtracts the bill in plan 4.1's sense.
- *On the phone only.* Nothing reads the table for an upload, a sync or telemetry. "Borrar datos del teléfono" keeps the
  entries exactly as it keeps the car amount (`LocalDataDao.eraseHistory` erases history, not costs; its dialog says
  "Tu cuenta, tus costos y tus límites se conservan"). Backup and device transfer exclude the whole database. Saving does
  not go through `RollupRecomputer.editCosts`: the rollups that summaries and uploads read use the running cost only, and
  every screen of the bill observes the table.

**What the driver sees.**
- Tus costos: the section is now "Tus gastos fijos": "Renta o crédito", "Seguro", "Celular", each with "$900 al mes ·
  Qualitas" or "Agregar"; then "Renta, crédito o seguro" (only as above); then, when the bill today is above zero, "En
  total: $1,754 a la semana", and "Lo ves en tu semana. No cambia el semáforo."
- Each sheet: "Cuánto pagas", "Cada" semana · quincena · mes · año, "Opcional", the provider ("A quién le pagas",
  "Aseguradora", "Compañía"), the plan ("Tipo" Renta · Crédito; "Cobertura" Amplia · Limitada · Responsabilidad civil and
  "¿Cubre viajes por app?" Sí · No · No sé; "Tipo" Prepago · Plan mensual, "Datos, en GB" and the fuel sheet's check
  row "Datos ilimitados" (a checkbox to TalkBack), which clears and hides the GB field; a chosen word tapped again is cleared; a GB entry that is not
  one clean figure, such as "5 GB + 2 GB" or "-5", is dropped at save and the expense still saves), "Lo ves en tu semana. No cambia el semáforo.", Guardar, and Quitar once saved ("¿Quitar
  el seguro?" · "Deja de aparecer en tu semana desde hoy, lunes 14 dic. Lo anterior se conserva."). While an earlier
  amount is in force, rent and insurance say: "Tu monto de Renta, crédito o seguro ($1,500 a la semana) sigue contando.
  Si ya incluye este gasto, quítalo ahí para no contarlo dos veces." The draft survives process death.
- Semana and Ajustes name the bill by what it holds (`billName`): "El coche" (the earlier amount, rent, insurance), "El
  celular", "El coche y el celular" ("…, cubiertos el martes"); in Ajustes "coche", "celular", "coche y celular".

**Proof.** `FixedExpensesTest`, `V11MigrationTest` (`:data`); `CarWeekTest`, `V4RepositoriesTest` (`:metrics`);
`FixedExpenseViewModelTest`, `CostEditorsViewModelTest`, `AjustesViewModelTest`, `WeekPresentationTest`,
`GananciasViewModelTest`, `PrivacyViewModelsTest`, `CostsScreenTest`, `SettingsFramesTest` (`:ui`); the instrumented
`KomparaDatabaseMigrationTest` has 10 → 11 and 1 → 11 (not run: no device). Baselines re-recorded: `costs_J3_*` (4),
`costs_electric_day_393_1.0`, `costs_direct_day_393_1.0`; new: `costs_gastos_*` (2), `costs_renta_day_393_1.0`,
`costs_seguro_*` (2), `costs_celular_*` (2, the sheets at 2× on 360 dp). Gate (`verifyReadOnlyCapture assembleDebug
testDebugUnitTest lintDebug lintRelease`): 2,511 unit tests, none failed or skipped. Open debt: TD-V4-76 to TD-V4-82.

**Codex review fixes (2026-12-18).** The bill adds yearly amounts and divides once (above; `FixedExpensesTest`,
`CarWeekTest`, `AjustesViewModelTest` assert $237.50 shown $238, exactly $300 and the $300 week covered); the phone's data
is read whole (`FixedExpenseViewModelTest`); the no-change test now goes through `OfferRecorder.counterOffers` on a DiDi
offer under the mínimo ($107 and $131 before and after every expense); "Datos ilimitados" is a check row. Baselines
re-recorded: `costs_celular_day_393_1.0`, `costs_celular_night_360_2.0`; new: `costs_celular-ilimitados_day_393_1.0`.
Gate: 2,515 unit tests, none failed or skipped.

## S-025 (2026-12-18): Ask Kompara ("Pregúntale a Kompara")

Branch `feat/s025-ask-kompara` (from `feat/s026-driver-expenses`, still 0.3.1). B-094 is the server (`backend/README.md`,
section `POST /v1/ask`), B-095 the phone. Off on both sides: the server mounts the route only with `ENABLE_ASK=true`, and
the phone shows no entry point until `GET /v1/config/app` says `askEnabled`. No device run yet; no kit frame exists, so the
screen is built from the launch set's components.

**The rule.** The app computes every number; the AI only words the answer. The phone sends the question and a list of
facts (id, label, value exactly as a screen displays it). The server's model answers with a template in which every
figure is a `{fact_id}` placeholder; the phone checks it and fills in the values, so an answer can only show figures
Ganancias, Comparar, IMSS or Ajustes show. Nothing about a live offer is asked or answered here; that stays with the chip.

**The rules as built.**
- *Facts* (`ui/ask/AskFacts.kt`, one builder). Read from the repositories the screens read (`RepositoryAskFacts`: today and
  yesterday, this week and last week, Comparar's 28 days, IMSS's month, the settings), each at the instant its own screen
  reads it: Ganancias and Comparar at the clock's instant (Comparar's figures depend on the day only, `AskSourcesTest`),
  IMSS at `imssInstant`, the start of the minute, the one function `ImssViewModel` also uses. Values are taken from the
  screens' own presentation: `DayPresentation` (Hoy, Ayer), `WeekPresentation` (Semana, its days, its best day, the weekly
  bill's bar as drawn: label and figure), `TuPresentation` (each drawn app, weekday and hour block with its printed rate,
  and what each sentence states: best, worst, the printed gap, ties, the one app; while it gathers, its count and "30
  viajes" as K2 writes it), `ImssPresentation` (the month, the amount, each app's amount, pace and shortfall as the sentence
  prints them), `Formatters` and `ThresholdEditor` (cost per km, the weekly bill, the meta and the mínimo with "por km,
  neto"). To make that possible without a second calculation, `TuQuestion` carries its `readings` (its accessible
  description is built from them) and its `claim` (its sentence is built from it), `ImssBlock` its `pace` and `short` (its
  sentence prints them), and `DayPresentation` its `online` hours (its quiet line prints them). Comparisons and "best" are
  facts of their own. A fact is sent only when its screen shows that figure in that state: a day whose only trips had no
  fare read is said as Semana's bar says it ("Falta la tarifa de 1 viaje"), never as its $0; a day or week with no fare
  read has its trips and missing fares but no amount, hours or calculation; Comparar's groups under 3 trips have no rate,
  and nothing is compared before 30 trips; each period's labels name its own running cost ("gasolina" or "energía", from
  its own Cómo se calculó). What a screen says it has no data for ("Aún no hay viajes hoy", "Aún no podemos comparar tus
  días.", K2's line, "Tu costo por km no está confirmado") goes in `missing`. No address, passenger, id or time of a single
  trip; the wire bounds (id pattern, 150 facts, labels 160, values 60, 20 missing items) are enforced by dropping what would
  break them.
- *No trips yet.* With no trip ever taken (`PeriodMoneyRepository.hasTakenTrip`, the same rule Ganancias counts trips by:
  an accepted trip, one whose fare was never read included; offers seen, declined or left do not count; the ledger is read
  newest first, 50 trips at a time, never all at once), the phone answers
  itself: "Todavía no tengo viajes tuyos. Cuando el semáforo lea las ofertas de tus primeros viajes, te podré contestar."
  No request is made.
- *The check* (`sync/ask/AskAnswerCheck.kt`). The server's `validateAskAnswer` rule for rule and in the same order (shape,
  charset, unknown placeholder, placeholder boundary, number word, ungrounded), with NFC first; `out_of_scope` always shows
  the fixed line, whatever text arrived. The phone is the authority: a reply that fails is not shown, and the driver reads
  "No pude contestar eso. Prueba a preguntarlo de otra forma." Substitution replaces each placeholder with its fact's value.
  `AskAnswerCheckTest` reads `backend/src/ask/validator-cases.json` (the server's 81 cases, word list, alphabet and
  out-of-scope line) and runs every case through the phone's check, so the two cannot drift. The server's prompt shows the
  phone's own ids and shapes ("Hoy llevas {hoy.ganancia} en {hoy.viajes}.") and says a value may already carry its noun.
- *Consent* (`Settings.askConsentAccepted`, key `ask_consent_v1`). Before the first question the screen says what is sent
  (the question as given, and the summary), to whom and with which identifier, what Kompara does not add, who computes, and
  who listens and reads aloud; "Acepto" stores it, "Ahora no" goes back. It is read from storage at the moment of asking.
  Tus datos shows "Pregúntale a Kompara" only once accepted; "Retirar" withdraws it and the next visit asks again; "Qué
  sale del teléfono" then lists it. The rest of the app is the same either way. Storage fails closed: settings that cannot
  be read are no consent (read again once an "Acepto" is saved, so storage that recovers lands on the questions); an
  "Acepto" that cannot be saved keeps the consent up with "No pudimos guardar tu respuesta.
  Inténtalo otra vez."; a config that cannot be read hides the icon. Nothing of it can crash the shell (`AskStorageTest`).
- *Voice.* In: the system's speech activity (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`, `es-MX`), so no microphone
  permission; a phone without one shows no microphone. Out: `TextToSpeech` only with an installed Spanish voice that needs no
  network (`isNetworkConnectionRequired` false, its features known and with no `notInstalled` or network-synthesis
  feature), Mexican first, set with
  `setVoice` and checked again before every utterance; with none, a null voice or a refused `setVoice`, the answer is shown
  and nothing is said (`TtsSpeakerTest`). The reply to a spoken question is read aloud (any reply, the error lines
  included), a typed one is not; speech stops when the driver asks again or the screen stops. The manifest adds two
  `<queries>` intents (`RECOGNIZE_SPEECH`, `TTS_SERVICE`) and no permission.
- *Typing.* The question screen takes the keyboard's inset (`imePadding`, as `ScreenScaffold` does), so the field and
  "Enviar" stay above it, and the microphone and its line step aside while the keyboard is up.
- *Entry.* One icon beside the gear on the three tab roots while the cached config says `askEnabled` (false until read).
  No fourth tab, no paywall.
- *Client* (`ApiClient.ask`, `AskService`). `POST /v1/ask` with `X-Device-Id` (the install's identifier) and no bearer,
  waiting up to 30 s (the server's 20 s budget; the client's `HttpTimeout` plugin is installed with no defaults, so other
  calls are unchanged). A 401 registers the device (`POST /v1/devices/register`) and sends once more. 429 `daily_limit` →
  "Llegaste al límite de hoy. Mañana puedes preguntar otra vez."; 503, 404, 5xx or a second 401 → "Por ahora no puedo
  contestar. Intenta más tarde."; no network or a timeout → "No hay conexión. Revisa tu internet y vuelve a preguntar.";
  400 or an unreadable body → the "No pude contestar" line.
- *Nothing stored by Kompara.* This visit's questions and replies live in `AskViewModel` only (no `SavedStateHandle`); the
  typed question is not kept in saved state either. No log, print or telemetry of the app touches a question, a fact or a
  reply, and the only write is the consent. Android's Recents thumbnail can still show the conversation, as it shows any
  screen (TD-V4-92).

**What the driver sees.** "Pregúntale a Kompara" under the shell's back arrow. Consent: "Antes de tu primera pregunta",
"Qué se envía: tu pregunta, tal como la escribes o la dices, y un resumen de tus números: tus totales, lo que te deja cada
app, cada día y cada hora, tus costos y gastos fijos, tu meta y tu mínimo, y tu avance para el IMSS.", "A quién: a un
servicio de inteligencia artificial, Claude, de Anthropic, a través del servidor de Kompara. Kompara usa el identificador
de tu instalación para contar tus preguntas del día.", "Qué no envía Kompara por su cuenta: capturas de pantalla,
direcciones ni datos de pasajeros. Tampoco los pongas en tu pregunta.", "Quién hace las cuentas: tu teléfono calcula todas
las cifras; la inteligencia artificial solo redacta la respuesta.", "Si preguntas por voz: el dictado lo hace el servicio de
voz de tu teléfono. La respuesta se lee en voz alta solo con una voz instalada en tu teléfono.", "Puedes retirar tu permiso
cuando quieras en Ajustes, Tus datos. Sin él, el resto de Kompara funciona igual.", "Acepto", "Ahora no" (and, if "Acepto"
could not be saved, "No pudimos guardar tu respuesta. Inténtalo otra vez."). Then: "Pregúntame sobre tus viajes, tus
ganancias, tus horas y tus costos.", "Por ejemplo", the three examples ("¿Cómo me fue hoy?", "¿A qué hora es mejor salir
mañana?", "¿Me deja más Uber o DiDi?"; the brief's "conviene" is wording the launch set retired and `V3SurfaceContractTest`
keeps out of production copy), each question with its reply ("Revisando tus números…" while waiting), the field "Escribe
tu pregunta" with "Enviar", the microphone ("Preguntar por voz") and "Si vas manejando, pregunta por voz." Tus datos, once
accepted: "Pregúntale a Kompara" ("Aceptaste enviar tus preguntas y un resumen de tus números"), its dialog "¿Dejar de usar
Pregúntale a Kompara?" with "Retirar", and in "Qué sale del teléfono": "Pregúntale a Kompara manda tu pregunta, tal como la
haces, y un resumen de tus números a Claude, de Anthropic, por el servidor de Kompara. Kompara no agrega capturas,
direcciones ni datos de pasajeros."

**Proof.** `AskAnswerCheckTest`, `AskServiceTest`, `PaywallConfigRepositoryTest` (`:sync`); `PrivacyPreferencesTest`
(`:data`); `V4RepositoriesTest` (`:metrics`, `hasTakenTrip`); `AskFactsTest`, `AskSourcesTest`, `AskViewModelTest`,
`AskStorageTest`, `TtsSpeakerTest`, `AskScreenTest`, `AskEntryTest` (`:ui`); `src/ask/ask.test.ts` (backend, the prompt's
examples). Baselines: `ask_consent_*`, `ask_empty_*`, `ask_answers_*` (day 393 1× and night 360 2× each); the Codex round
re-recorded `ask_consent_*` only (the new wording); no earlier baseline changed. Gate (`verifyReadOnlyCapture
assembleDebug testDebugUnitTest lintDebug lintRelease`): 2,576 unit tests, none failed or skipped; the merged manifest's ten
permissions are the same as before; backend `pnpm test` (818) and `pnpm typecheck` green. Open debt: TD-V4-83 to TD-V4-94.

## Debt batch (2026-12-18): TD-V4-79, 80, 81, 82, 91 and TD-018

Branch `chore/e011-debt` (from `feat/s025-ask-kompara`, still 0.3.1). Each entry's resolution, with its tests, is in
`techdebt.md`.
- *TD-V4-79.* Tus costos reads the day from `clock.moments()`, as Ajustes does, so its rows and "En total" change at
  midnight. An open expense sheet updates its notice, Quitar and the removal dialog's date as the day changes and never
  resets the draft. The car sheet's dialog takes its date when it is shown.
- *TD-V4-80 (narrowed, not closed).* `CarWeek.coveredOn` decides covered, "Te faltan" and "Tuyo" on both sides rounded to
  the centavo (half up), and "Tuyo" never goes below zero. Trip contributions are unchanged. Codex's $200 week ($8,000 a
  year + $200 a month, one $234.10 trip of 12 km) now reads covered through `weekSnapshot`; a week a centavo short still
  reads short. Ties on a fraction of a centavo, and any week within 50 centavos under its bill, can still read "Te faltan
  $0" (Codex's $200.125 week); what remains is in the entry.
- *TD-V4-81.* `CarCharge` keeps the weekly amount and divides it once, so the unlinked day and month ledgers print "$243 ÷ 7
  días" for a $242.50 bill, not $242.
- *TD-V4-82.* Gasolina / Eléctrico are radio buttons to TalkBack (`SettingsValueRow(selected = …)` in a `selectableGroup`).
  "Datos ilimitados" is still a checkbox.
- *TD-V4-91.* The shell refreshes the app config when the app comes to the foreground, under its 6-hour TTL, and
  `refresh()` runs one at a time, so start-up and the first foreground share one request. A 404 on the question itself (not
  on registering the device) is only a candidate: the phone fetches the config at once, under the same lock, and Ask is
  switched off only if that fetch says `askEnabled = false`. That fetch is cached as any refresh is, the paywall flag and the
  TTL's start included. Switched off, the icon goes and the open screen shows "Por ahora no puedo contestar. Intenta más
  tarde." once, then hides its field, Enviar and microphone. An unconfirmed 404, no connection or a 503 is "unavailable" and
  the driver can ask again. New debt: TD-V4-103, TD-V4-104.
- *Codex re-review.* An open expense sheet whose midnight re-read fails keeps its fields and only adds the load error. Tests
  were tightened where Codex showed a regression could pass: the refresh lock (explicit synchronisation instead of a delay;
  with the lock removed, two tests now fail) and Quitar changing at midnight.
- *TD-018 (backend).* PR-A had already made dry runs skip the storage write (`e168acbe`), so only the entry was closed. One
  test now also checks that storage holds only the real import's original.

No string the driver sees is new or changed. No baseline moved. Gate (`verifyReadOnlyCapture assembleDebug
testDebugUnitTest lintDebug lintRelease --rerun-tasks`): 2,590 unit tests, none failed or skipped; after the Codex
re-review, 2,595. Backend `pnpm test`
(818) and `pnpm typecheck` are green.
