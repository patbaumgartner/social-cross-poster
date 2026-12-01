# UC-02 — Connect and manage multiple platform accounts

- **Actor:** Owner
- **Trigger:** Open Accounts in the active workspace
- **Preconditions:** Logged in; workspace active; integration has passed its verification gate
- **Related decisions:** ADR-001, ADR-006, ADR-007, ADR-011, ADR-013

## Main flow

1. List only this workspace's destinations, showing platform, kind, provider identity, host/instance, connection, health timestamp, and enabled state.
2. Add a connection through a provider-supported OAuth or pasted-credential flow. Offer another connection even when the workspace already has that platform.
3. Validate provider identity/rights through a documented read-only probe; encrypt secrets. Health checks do not create test posts.
4. Select explicit destinations exposed by that connection, such as a LinkedIn organization page or Telegram chat. Two pages/channels are two independently selectable destinations.
5. Label and enable destinations after validation. Display them in the workspace composer.
6. Reconnect, rotate secrets, check health, or disable a destination/connection. A connection-level change lists all dependent destinations.

## Alternative flows

- Failed validation preserves entered non-secret configuration as disabled; return a sanitized error.
- Expired credentials refresh only where granted; otherwise reconnect. A changed provider principal creates a new connection rather than retargeting scheduled content.
- OAuth binds to the initiating workspace/session; a tab switch cannot change where credentials land.
- Duplicate exact destination in the same workspace opens the existing entry. Platform alone is never a uniqueness key.
- Deletion archives the destination if history references it, cancels unclaimed dependent work, and reports in-flight uncertainty. A replacement account requires fresh publication approval.
- Telegram bot webhook ownership conflicts are rejected with an explanation; several chats can share one bot within a workspace.
- Experimental personal WhatsApp Status/Signal use UC-14 only after feasibility. **WhatsApp Business is not supported** and has no onboarding option.

## Postconditions and UI

Connections and destinations remain workspace-scoped; secrets never return to the browser after save. Show account labels plus stable identity/instance so similarly named brands are distinguishable. AI provider credentials belong to workspace AI settings, not social destinations.

## Review log

- 2026-11-13 — Reviewed against ADR-001, ADR-006, ADR-007, ADR-011 and ADR-013. Connection/destination split, OAuth workspace binding and encrypted secrets match ADR-006/ADR-007; the Telegram webhook-ownership conflict rule is owned by ADR-011 and was added to the related decisions. No behavior change.
- 2026-11-14 — **Partially implemented (first slice).** Flyway V2 adds workspace-scoped `connection` (platform, mode, provider principal, AES-256-GCM `secret_cipher`/`secret_nonce`/`secret_key_id`, health, enabled) and `account` destination tables with uniqueness on `(workspace_id, platform, provider_principal)` and `(workspace_id, platform, provider_account_id)`. `GET/POST /w/{slug}/accounts` lists and manages connections/destinations; the only wired platform is **telegram/pasted**, verified through a read-only `getMe` probe (`TelegramBotProbe`) with sanitized errors. Secrets are sealed with a versioned key from `APP_SECRETS_KEY`/`APP_SECRETS_KEY_ID` (fail-closed startup, AAD bound to workspace:platform:principal) and never rendered back. Deviations from the plan, to be revisited: a failed probe re-renders the page with a sanitized error **and** persists a disabled `unverified-*` connection row (fail-closed audit trail) instead of discarding the attempt; destination discovery is manual entry (provider account id + label) rather than an API discovery call in this slice; OAuth flows, refresh, and the remaining platforms (Bluesky, Mastodon, LinkedIn) are still pending their verification gates. Verified by `AccountFlowTest` (11 tests) + `SecretCipherTest` (6 tests), 27/27 green, plus a live smoke run (real `getMe` probe rejecting a bad token → disabled `unverified-` row, secret absent from the page).
- 2026-12-01 — **Second slice (Mastodon pasted connect).** A second wired platform joins the catalog: `MastodonProbe` (platform `mastodon`, mode `pasted` only) verifies a pasted `<instance-host> <access-token>` pair through the instance's documented read-only `GET /api/v1/accounts/verify_credentials` and stores the full `acct` (`user@instance`) as the provider principal, so the existing uniqueness, rotate, health and destination flows apply unchanged; destination kind `account` was added to the picker. The instance host is user input, so it is validated with the shared `SsrfHostRules` (arc42 §8): bare host[:port] only, hard-denied metadata names, fresh DNS resolution checked before the call, private/loopback/link-local/CGNAT denied unless the host is on the new operator allow-list `APP_PLATFORMS_ALLOWED_INTERNAL_HOSTS` (plain http only for allow-listed hosts; `APP_PLATFORMS_PROBE_TIMEOUT_MS`, default 15 s). The token travels only in the Authorization header of the probe call, never logged/rendered. Mastodon text publishing + mentions were wired later the same day (UC-05 continuation, see UC-05 review log: `MastodonPublisher`, `MastodonTextRules`, `MastodonMentionContract`; media wired via direct `/api/v2/media` upload (UC-13 slice, max 4 images)); Mastodon UNKNOWN reconciliation was wired later the same day (UC-07 slice — see UC-07 review log); OAuth flows, refresh, Bluesky and LinkedIn remain pending their verification gates. No schema change. Flyway is V1–V22. 486/486 tests green at this slice (`MastodonProbeTest` 6 against a local HttpServer incl. SSRF rejections, `AccountFlowTest` +2); 495/495 after the publisher slice.
