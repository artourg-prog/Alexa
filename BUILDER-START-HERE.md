# Builder starting point

Read [STATUS.md](STATUS.md) first. This repository owns Sofia Android (historical repository name Alexa).

## Builder entry rules

Read this file before changing code. Use the production source map below, not an older root application or a convenient historical branch. Existing branches and root history are retained; their presence is not evidence of current deployment.

For every future change, commit its code and the corresponding STATUS.md update together. Record the behavior changed, reason, tests actually run, skipped/failing checks, artifact version, publication and installation separately. Use English. A test on a computer does not prove installation, paper output, SMS delivery or customer acceptance. Do not weaken old regression assertions to pass a new change.

Keep credentials, signing keys, customer records, database exports, private diagnostics and production configuration outside Git. Never use live customer actions as tests. Publication/installation and changes to external services require the owner's applicable authorization. This source reconciliation does not deploy or install anything. Do not run paid workflows or automatically publish because this commit exists.

Before pushing, fetch and check the current branch head. Preserve other builders' work; never force-push over concurrent changes. See SOURCE-MANIFEST.json for the archived source bytes. Build in the mapped application directory with its own Gradle wrapper; configure the Android SDK/signing/runtime secrets locally. Device channels, packages, numbering and drivers are separate.

## Repository boundaries

Receipts/Scribe: artourg-prog/24ht-receipts. Daily Report and Reader: artourg-prog/24ht-daily-report. Pickups: artourg-prog/Pickups-Builder. Sofia Android: artourg-prog/Alexa. Phone receptionist implementation: artourg-prog/24ht-grok-receptionist; business policy: artourg-prog/24ht-receptionist. Active Orders: artourg-prog/24ht-active-orders. Browser scans: artourg-prog/24ht-scan-track. Twilio bridge: artourg-prog/ai-phone-bridge-us. Do not mix these sources or deployments.
