# 11. Risks and technical debt

## Risks

| Risk | Impact | Mitigation / residual limit |
|---|---|---|
| Tenant/brand confusion or missing workspace predicate | Wrong-brand publication or disclosure | Explicit context, composite constraints, negative tests, identity confirmation; one owner/host still trusts all workspaces |
| Remote write succeeds before response/crash | Duplicate publication on retry | UNKNOWN, staged references, provider idempotency/reconciliation, explicit duplicate-risk decision where unsupported |
| AI alters facts, token references, or brand context | Incorrect event communication | Minimal scoped context, comparisons, anchor warnings, human acceptance and factual review; no factual guarantee |
| AI provider retention or runaway usage | Privacy/cost exposure | Workspace opt-in, stateless requests, server-held keys, limits/reservations, current provider controls |
| API access, format, scope, or pricing changes, especially LinkedIn company-page rights | Initial required integration unavailable | Per-target dated record/probes and isolated adapters; mock tests alone do not establish access |
| Credentials expire or principal changes | Failed post or wrong identity | Connection health, verified refresh/reconnect, identity binding and reapproval |
| Public fetch/callback attack surface | Secret/media exposure | Narrow route contracts, fixed origin, trusted proxies, purpose-bound grants, SSRF and file validation |
| NAS data/key loss or inconsistent backup | Unrecoverable credentials/content | Maintenance backup, separate keys, isolated restore drill; ciphertext cannot recover a lost key |
| Latest release incompatibility or stale builder JVM | Failed build/runtime or false currency claim | Dated inventory, dependency/SBOM review, compatibility tests and explicit exception owner/date |
| Optional unofficial bridge instability/session leakage | Failed Status/story or account restriction | Feasibility gate, isolated pinned sessions, no audience fallback; outside core release |
| Single host/local media storage | Downtime | Accepted v1; restore-tested operations; multi-replica/HA needs a separate design |
| Provider still depends on temporary source after apparent import | Broken published image | Verify platform ingestion and source-independent media; revoke grant in integration tests; no permanent hosting fallback |

## Deferred capabilities and implementation gaps

The full P0–P2 feature set is implemented and tested (2026-11-14…2026-12-25): workspace-scoped accounts, contacts and content for Bluesky, Mastodon, Telegram and LinkedIn (personal + company page), with OAuth authorization-code flows and token refresh where providers support them; immutable drafts/revisions with per-destination previews, layered overrides and explicit approval; idempotent post-now submissions with SUCCESS/FAILED/UNKNOWN classification; durable retry jobs with bounded backoff and UNKNOWN reconciliation; read-only publication history; guarded remote edit/delete on confirmed deliveries; draft restore with a version-conflict guard; one-time schedules with explicit timezone and owner-resolved DST handling; same-workspace post duplication; failure notifications (in-app events, signed webhooks, SMTP, rate-limited outage summaries); a private media library with metadata-stripped derivatives, direct uploads and import grants; experimental-target gating with feasibility records; workspace creation, settings, profile, protected event facts/links, secret-free export and archive/reopen; optional AI assistance with budgeted dispatch and an explicit-accept suggestion lifecycle; and a responsive, accessible browser UI. The remaining platform integrations (X, Instagram, Threads, Facebook Pages) and backup tooling are future work, not completed safeguards. The Compose baseline (`docker-compose.yml`, app + private db) exists; setup guides and a published image do not yet. Video/extra formats, workspace-local calendar conveniences, contact import and HA remain later decisions. Shared multi-user/team features, recurring posts, cross-workspace campaigns/copy and permanent public image hosting are excluded.

Exact latest dependency combinations, buildpack runtime/architecture/library support, provider app approvals, and optional bridge operations need implementation evidence. Current candidates and investigation criteria live in the [technology baseline](../technologies.md) and [platform catalog](../platforms/README.md).
