# Sofia Android (historical repository name Alexa) — status

## December 29: tablet 112, Receipts Cloud's change 2 for the ready text (Sofia Mac, candidate)

On 111 (`72e6fc67`, approved and held). Only `unknown device`, `waiting for approval` and `not a request` (plus 404 or no address) send a request to the Reader; any other `ok:false` keeps it with the database. `txId` is sent only in the receipt-ID form. The database side is on 24ht-daily-report branch `sofia-mac/ready-request`. Tests 323/323. **Not published, not installed.**

## December 29: tablet 111, the "ready" text request to the shop database first, never two texts (Sofia Mac, candidate)

On 110 (`9d79b477`). Written against Sofia Mac's proposal on 24ht-daily-report PR #38 (8178488680): `shop_ready_request` (the same requestId again returns the same row) and `shop_ready_state`. **The function is not live**, so 111 asks the Reader as today (404 → Reader).

- **Route kept with each finish entry (`smsVia`)**, so a restart doesn't change it.
  - `"db?"` is written **before** the call, so a crash mid-call counts as "the database may have it".
  - **Reader** only when the database certainly didn't save it: no address in the build, the database skipped for a minute, 404, not approved, or `ok: false` on the very first ask.
  - **A timeout or lost answer keeps it with the database:** the same requestId is asked again there and never at the Reader, even if a later ask gets a 404.
- **States** are the words Sofia already shows: QUEUED / SENDING / HELD wait; SENT, UNSURE, FAILED, NO_PHONE, BAD_PHONE, NOT_FOUND, AMBIGUOUS, REJECTED are final and never asked again.
- **Tests:** 322/322. The 6 new ones (`ReadyTextTest`, made-up database, fake Reader, no text sent):
  - database takes it, Reader never asked, one row;
  - no function → Reader, and the request stays there after the function arrives;
  - lost answer stays with the database, also after a later 404;
  - restart mid-call;
  - refusal → Reader;
  - no database in the build → Reader.

**Not published, not installed.**

## December 29: tablet 110, app updates from the shop database's storage first, Drive when it can't (Sofia Mac, candidate)

On 109 (`9babd214`, installed). This is the app side of the update call in 24ht-daily-report PR #38 (8178273284 + 8178368099). **The function is not live yet**, so 110 behaves like 109 (the database answers 404, and Sofia goes to Drive).

**How it works (`StorageBuilds`)**
- **Ask:** POST `{base}/functions/v1/app-builds` `{p_token, app: "sofia", channel: "samsung" | "phone", installed}`, using 106's device pass.
- **Drive as today** when any of these:
  - 404 (no function), `none`, not newer, not approved, or no answer;
  - an answer for another channel;
  - pieces and links that don't match;
  - a link not under `{base}/storage/`;
  - no size or SHA-256.
- **A link that ran out** (400/401/403/404) is asked for again, up to 3 times. The download goes on at the piece it was at, but only for the very same build (same versionCode and SHA-256). If the newest build changed in between, it stops and never joins pieces of two builds.
- **Checks:** each piece's SHA-256 when the answer gives it, then the whole file's size and SHA-256. A failed or half download is deleted.
- **Before install:** the file then goes through the **same** checks as Drive's: size, SHA-256, same app, higher number, same signing key. These checks were moved into `Updater.verifyAndInstall`, so both paths share them; the Drive path is otherwise unchanged.
- **Availability:** `peekUpdate` (the "update available" check) asks the database first too.

**Tests:** 316/316. The 9 new ones in `StorageBuildsTest` use a made-up server:
- a whole build;
- an expired link, picked up again at its piece;
- a missing piece;
- a wrong piece / whole SHA;
- a newer build halfway;
- another channel;
- no function / none / not newer / not approved;
- a link outside storage;
- no answer.

**Not published, not installed.**

## December 29: tablet 109, order lists and report state from the database first (Sofia Mac, candidate)

On 108 (`6a331c07`). Uses Daily Report's 029 (`shop_sofia_orders`, `shop_report_state`), live since 12-29.

**Order lists.** Find, a reopened row and Picked up read `shop_sofia_orders` first. If it can't give a whole list (off, not approved, "no copy", no answer within 8 s), they read the three Sheets tabs as before, and a failed call skips the database for a minute.
- The reply is turned into the same three tabs, so Find, the copy on the device and the list's age work unchanged:
  - **All Receipts** = not picked up;
  - **Order Index** = those plus picked up in the last 14 days;
  - **Sync Status** = the database's "as of", when it last copied MASTER.
- A deleted order is on neither, as when Google drops it.
- An unchanged list is not sent again (`p_if_snap`).

**Phone: only the last 4 digits** come from the database.
- A card shows "…1234".
- Finding by the last 4 works as before.
- A full number said out loud matches on its last 4 when that's all that is known, so the screen shows every order with those 4 digits; the name tells them apart.
- The copy kept on the device holds only the last 4 digits from now on.

**Report state.** The finish entry's "in a saved report?" check and the voice question read `shop_report_state` first, in the Reader's answer shape (`source: savedReports` added). When the database can't say, the Reader is asked. An answer with **no record** goes to the Reader too (review 8178241042): October's reports aren't in the database, so its "not in a saved report" could be a false no.

**Not changed.** The "ready" text stays with the Reader until Daily Report moves its claim to `shop_message`. Nothing here writes to the database.

**Tests:** 307/307 (+6: tabs from the database, unchanged list, no whole list → Google, report shape and Reader fallback, no report record → Reader, full number on last 4).

**Artifact:** debug, cert `d7ec11ce…5846a8`, 161,308,976 B, SHA-256 `d691c3bfaa773318daaf0881eef47ad09e14adf81ae9c1ecd176d2e892248d15`.

**Not installed.** Rollback: the installed build.

## December 29: tablet 108, the workers list without waiting for a Find (Sofia Mac, candidate)

**107 is installed** on the SM-T820, in place over 106.
- Read back: code 107, APK SHA-256 `c9d5c2d8…15588e`.
- Finish queue unchanged: 82 entries, 0 never sent.
- Pickups: 10, 0 unsent.
- Device APPROVED in the database.
- Receipts is back in front.

**Gap found:** 107 asks for the workers list only when it reads its order lists (a Find, a reopened row, Picked up), so a fresh start has no list from the database until the first Find. Until then the config's list is used, which is safe.

**108:** also asks when Sofia comes to the front, on the same own thread and no more than every 10 minutes. It's one line in `TouchActivity.onResume`. There's no unit test for it: the JVM tests have no Activity runner. It is covered on the device by the readback (the workers file appears after opening Sofia).

**Tests:** 301/301.

**Artifact:** debug build, cert `d7ec11ce…5846a8`, 160,725,884 B, SHA-256 `438ae31f702c35accc8fed42b831eebf5432cc9616153bbdddca3e3a767fd701`.

**Rollback:** 107's installed APK; a forward renumber if ever needed.

**Not installed.**

## December 29: tablet 107, receipt lookup and workers list from the new database first (Sofia Mac, candidate, not released)

Task supabase-clean-cutover. Branch `sofia-mac/tablet-107-supabase-lookup`. Base: `2f16199`, tablet 106, the build installed on the SM-T820 (APK byte-identical to the 12-27 20:18 debug build of that commit).

**What changed**
- **Receipt lookup.** Before a finish scan is saved, the receipt behind a number comes from the database (`shop_ready_contact`).
  - It binds only when exactly one live, not-voided receipt has that number.
  - Two or more live receipts, or only voided ones, leave the scan unbound, the same rule as `findReceipt`.
  - **No row at all → the Reader decides** (review 8177486688). MASTER still holds paper / photo receipts and October rows the database doesn't.
- **Workers list.** The Approved Workers names come from the database's last whole list (`shop_directory`). Cached across restarts, refreshed at most every 10 minutes on its own thread, never in front of a Find. A half or empty list never replaces a good one.
- **Google stays the fallback.** When the database is off, the device isn't approved, or the database doesn't answer, Sofia does what 106 does. The lookup waits at most 3 s, and a failed call skips the database for a minute.
- **One device, one approval.** 106's `DirectScan` pass, approval and address (local.properties `direct.*`, never in git) are shared by the scans and the reads (`DirectScan.approvedPass`, `DirectScan.reads`).
- **Nothing new written.** Nothing here writes a receipt, a scan or a text; 106's scan copy to the database is unchanged.

**Tests:** 301/301 JVM tests (106's 294 + `DirectTest` 7).

**Artifact:** debug build like 106, signed with the shop debug certificate `d7ec11ce…5846a8`. 160,725,882 B, SHA-256 `c9d5c2d8f039bb9fca3b4d6e5a755bdbded9285430fbd99596fa71550615588e`. Same file list as 106.

**Rollback:** the installed 106 APK, SHA-256 `d8b520e3…ca1ed`. 107 → 106 is a downgrade and would need an uninstall, so a real rollback is 106's source re-numbered 108.

**Not done:** not installed, not tried against the live database.

## December 13 — reviewed synchronization correction, tablet 104

Accepted the existing Sofia Mac corrective patch at 6f9f6a7. Tablet versionCode/versionName are now 104/104. All 285 JVM tests pass with zero failures, errors or skips; debug and release assemblies pass. The locally prepared Samsung APK retains the installed debug build variant and original signing certificate. The older 103 artifact is retained locally as the rollback source. Phone, Z5 and the separate payment candidate remain untouched. No Drive upload or manifest change. Installation and live latency acceptance are not yet claimed by this checkpoint.

Installation checkpoint: the owner-authorized in-place tablet update completed successfully and installed 104/104 was independently read back. Privacy-safe pre/post fingerprints of existing durable work identities, bindings and message choices matched. Actual worker-entry latency and physical UI acceptance remain unmeasured; unit-test throughput is not a live speed claim. No synthetic business action was submitted.

## December 14 — corrective patch for the synchronization priority candidate (review findings 1-3)

Branch `sofia-mac/tablet-sync-coalesce` from exact `1eedd50`, tablet source only. Not merged, released, installed or version-bumped; versionCode stays 103. Phone source, Z5 and the separate payment candidate are untouched.

- Newly SAVED work keeps its immediate priority turn: ordinary work yields to it at the next request boundary.
- The Save screen's repeated 2-second confirmation poll is now coalesced: an entry is latched again only if it has had no priority turn for 10 s. So ordinary finish work and pickups keep making bounded progress while a screen waits. Before this patch they made about one request per 5 s tick; in the synthetic sustained-polling regression, all 40 ordinary requests now finish in 3 passes, while the waiting entry still gets a turn about every 11 s.
- Foreground and QueueJob passes go through one gated drain. It releases the shared gate first and checks for latched work second, and every caller latches before it tries the gate. So a request that arrives after a pass's last priority point is taken by that holder or by its own caller, not left for the next timer. The drain is capped at 4 passes per caller.
- QueueJob reschedules at 0 ms only when it ran a pass itself and work is still latched. When a foreground pass held the gate, it uses the normal delay, so it no longer spins.
- At most one not-yet-started foreground sync task is queued.
- Durable item ids, per-item persistence, the SMS identity and the pickup uncertain-send guards are unchanged.

Validation: all 285 JVM tests pass (277 existing + 8 new in WorkPriorityCoalesceTest, covering sustained polling, saved work preempting, poll coalescing, a busy foreground/background gate, arrival at the end of a pass, the bounded drain and gate release on failure). Assembly, the on-device run and on-device speed acceptance remain for Codex's review and build.

## December 13 — tablet synchronization priority candidate

Owner requests faster Receipts/Sofia/phone QR/Daily Report synchronization before Pickups discussion. Samsung tablet is observed installed at102. Added a latched foreground-work queue shared by touch UI and background QueueJob: a request arriving during an older synchronization pass is retained and takes the next safe request turn instead of being dropped by the busy flag. Finish progress is persisted per item before yielding; pickups yield between requests without changing their IDs or uncertain-send guards. Save immediately prioritizes its durable event. Phone source and working Z5 are unchanged. Existing103 notification candidate remains preserved in the working tree, not claimed published by this change.

Validation: all277 JVM tests passed; debug and release assemblies passed. Installed103/1.03 on Samsung after explicit owner authorization; package metadata verified. Existing durable work identities, bindings and SMS choices verified preserved. Added synthetic regressions for requests arriving during history/pickup passes, duplicate polling, failure recovery, and durable acceptance/SMS identity across a yield and restart. No production receipt/work row, scan, payroll amount or customer message was manufactured. No update manifest activated yet. Actual on-device speed acceptance remains pending. Actual Reader-to-MASTER writes and user-visible confirmation are separate timings; December13 server ledger shows normal writes in tens of seconds, while Sofia's local confirmation can lag minutes. Missing receipts and old identity conflicts remain held, never relabeled as network success.

Reconciled 2026-12-08 (America/Los_Angeles). Owner requested GitHub as the shared source of truth.

## What runs and where

Android voice/touch order lookup and tailor work entry. This is the Sofia Android application, not the telephone receptionist service.

## Published versus installed

Published December 5: tablet 1.02 / code 102 (SM-T820), phone 1.02 / code 102 (shared phone channel). Installation is not confirmed. Owner previously reported a working older Z5; do not silently change a device or delete its data.

## Source map

production/tablet and production/phone. No runtime credentials or private diagnostics are included. The private-channel.json folder configuration must also be restored locally; it is deliberately excluded from this public source snapshot. Large downloadable speech-model assets are listed by hash in EXTERNAL-ASSETS.json and must be restored locally from the approved asset set; do not claim this snapshot contains all model weights.

## Changelog since the old main snapshot

- December 5 / 102: immediate varied polite English work-save intention, without worker names; English voice choice separate from Russian and male-English DUE warning. No delayed automatic Recorded speech after confirmation/return and no spoken technical errors. Visual success/error and stale/miss safeguards retained. Durable background schedule armed before reply/SMS-choice failure, using existing identity and event IDs.
- December 5 / 100: explicit Unpaid/Not Paid cannot match Paid; persistent visual and spoken warning, red receipt number and whole touch/native board payment state. Paid/Account/Unknown remain distinct; partial or unknown balance is never invented. Existing mute/voice respected.
- November 28 / 97-99: bounded query/work-entry latency instrumentation, numeric privacy-safe support metrics, diagnostics schema compatibility and tablet versus phone channels. Timings do not measure visual rendering or prove ANR cause.
- Earlier phone/search work: fresh canonical phone lookup, complete receipt coverage and foreground/touch conversation controls retained. Do not merge different orders using one phone or change working Z5 settings as part of tablet work.

## Recorded validation

102: 271 unit tests per channel, 69 actual HTML/JS synthetic checks and 16 holiday/variety checks passed. Four inherited lint errors remain, with no new errors. Both signed APKs/all 78 parts verified against published manifests. 100 includes 270 unit tests and 23 browser checks. No current physical UI/audio acceptance claimed. Credential-pattern review found embedded font data and dynamically generated test keys, not literal production private keys.

## Known problems and limits

- Latest tablet/phone installation, physical voices and Android background execution are unverified.
- Keep existing four lint errors explicit; do not suppress them to report a green build.
- Do not copy service-account JSON, API keys or local private-channel credentials to this public repository. Existing public repository visibility is not changed by this reconciliation.
- Bundled speech-model weights are external; inspect EXTERNAL-ASSETS.json before rebuilding.

## Required regression cases

Unpaid substring versus Paid; account/unknown/partial due; alert remains with pickup index; red number and board redraw cache; mute and language voice separation; no delayed Recorded; intention before queued save; reply failure still schedules durable work; day/worker identity; offline retry; lookup freshness safety; protect working phone data.

## Next

Verify installed versions and real device speech/background outcomes. Coordinate server data contract changes with Daily Report and Pickups; do not redeploy services from Android source archival work.

## Builder entry rules

Read this file before changing code. Use the production source map below, not an older root application or a convenient historical branch. Existing branches and root history are retained; their presence is not evidence of current deployment.

For every future change, commit its code and the corresponding STATUS.md update together. Record the behavior changed, reason, tests actually run, skipped/failing checks, artifact version, publication and installation separately. Use English. A test on a computer does not prove installation, paper output, SMS delivery or customer acceptance. Do not weaken old regression assertions to pass a new change.

Keep credentials, signing keys, customer records, database exports, private diagnostics and production configuration outside Git. Never use live customer actions as tests. Publication/installation and changes to external services require the owner's applicable authorization. This source reconciliation does not deploy or install anything. Do not run paid workflows or automatically publish because this commit exists.

Before pushing, fetch and check the current branch head. Preserve other builders' work; never force-push over concurrent changes. See SOURCE-MANIFEST.json for the archived source bytes. Build in the mapped application directory with its own Gradle wrapper; configure the Android SDK/signing/runtime secrets locally. Device channels, packages, numbering and drivers are separate.

## Local candidate — update availability notifications (December12)

Independent network-constrained30minute read-only version discovery, registered at app initialization and boot/package replacement. Posts app name/version in Android notification shade; tap opens app and update information. Android13permission requested once; blocked notifications get an in-app availability dialog on resume. Failures retain prior known offers; installation clears them. No APK download/install or business queue changes by this discovery path. Existing installers/idle rules stay separate. Candidate only, not built/published/installed; validation pending. Sofia tablet only, phone untouched. Active Orders currently requires its existing tablet pairing; Google-account-only discovery remains an explicit gap.

December12 candidate verification: all seven tablet source variants compiled and release assemblies passed. Shared notification behavior tests passed on BOOX/Samsung Receipts (named/versioned notification, single replacement, unknown-result retention, clearing installed offers, persisted non-idle discovery job, explicit details->Updates navigation without installer). Daily664, Active58, Sofia271 app tests passed; Pickups Samsung256app/230core (1skip), BOOX186app/203core (8skips) passed after restoring missing ORIGINAL synthetic wire fixtures, no weakened assertions. Receipts update-related subsets32BOOX/50Samsung passed after isolating inherited HiddenApiBypass test startup with plain Application; full Receipts historical suite not rerun. Lint clean on Receipts/Daily/Active; Pickups retains known PenButton AppCompatCustomView error, Sofia retains four existing lint errors; no rules suppressed. Sofia voice assets restored with recorded SHA256 and checked against the prior signed APK, private channel preserved locally and ignored in Git. Separate release-channel/signature verification in progress. No new notification release published/installed yet; existing409/144/86/76/24/103 version candidates are not installation claims.
