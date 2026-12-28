# Sofia Android (repository Alexa) — builder instructions

Read AGENTS.md, STATUS.md and BUILDER-START-HERE.md first. This repository is PUBLIC: never commit or post keys, credentials, private configs, customer names or phones, sheet/Drive/project ids, or private diagnostics.

## GitHub is the record (owner, 2026-12-28)

Working rule: https://github.com/artourg-prog/24ht-receipts/issues/99#issuecomment-8167347546

- Every owner request, decision, result, release, install and blocker is posted on GitHub promptly. Owner requests are quoted faithfully. This applies even when the owner talks to the builder directly and nobody asked for a report.
- Sofia's coordination channel is artourg-prog/Alexa issue #4 (public: code-level, sanitized). Private operational context goes in the existing private task issue. Post a copy or pointer in 24ht-receipts#99 whenever Receipts Cloud must know or review something, and begin it with "To: Receipts Cloud".
- Review requests: "READY FOR REVIEW" with the repo, branch, exact SHA, versions and tests. For anything urgent, also post a one-line pointer on 24ht-receipts PR #22.
- Hand-offs between Mac builders happen on GitHub, in the target's issue or PR, quoting the owner. Receipts Mac is the owner's main contact.
- Never put secrets or customer data on GitHub. Keep prepared / tested / published / installed / physically verified apart.
