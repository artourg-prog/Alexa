# Tablet Sofia request diagnostics

Owner requested correct measurement/counting of delays and errors and publication. Candidate0.98(98), based on published tablet0.97, changes instrumentation only. Exact source/remote release evidence follows in this folder. No device installation asserted.

Per-request monotonic measurements cover time queued, Pickups snapshot, Sheets read and total until the backend prepares its reply. Each request owns its counters and random diagnostic correlation reference, so overlapping refreshes cannot overwrite another request's timings. Search, reopen and work-entry requests are counted separately. A five-second duration is marked slow; a ten-second watchdog records still-waiting requests, including those still queued, without interrupting business work. Returned access/unavailable/degraded responses count as failures even when the legacy span wrapper completed normally.

One current daily preference record stores started/completed/slow/error/stalled counts and maximum times. It is attached to the existing bounded Wi-Fi diagnostic package, so recent background events cannot hide all daily search counts. After19:00 schedule, receiver, one-pending-package/full acknowledgement, retention and client UI/business guards are unchanged. No customer/phone/query/amount/audio/credential fields are exported.

Validation:320 tests pass, including9 timing/counter regressions; assembly passes. Current Reader87 accepts the new generic numeric metrics in5 offline contract/privacy checks. Four pre-existing lint errors remain unchanged: audio permission analysis, legacy back navigation, SemanticClient API33 and Wake API34. Lint is not reported green. The existing0.95 assets/speech models remain untouched.

Today's real received packet: tablet build96, all4 parts,103 events, received around19:20 Las Vegas. No lookup event; background finish-server calls reached6.594seconds. No newer actual Sofia packet was present at this read. This does not reproduce the owner's specific slow search.

Limits: total timing ends at backend reply preparation, not measured visual rendering. The metadata does not by itself identify an Android ANR's blocked thread. True bounded server-side one-order lookup is a separate change, not part of this diagnostics release. Phone and Z5 publication channels remain untouched. Physical install, new real packet and measured improvement remain open.
