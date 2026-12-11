# Integration catalog and verification policy

**Design inventory, reviewed 2026-11-13. No integration is implemented or certified here.** “Official” describes the upstream API, not this app's support or guaranteed access. The [plan](../../Plan.md) defines release gates.

## Candidate integrations

| Platform / destination kind | Planned approach | Delivery / constraints to verify |
|---|---|---|
| Bluesky | AT Protocol, app-password or supported OAuth — **connect + read-only probe wired 2026-12-07 (UC-02 fourth slice: pasted `<handle> <app-password>`, verified via `/.well-known/atproto-did` → DID document → PDS `app.bsky.actor.getProfile`, DID as principal, all hosts SSRF-validated incl. the DID-doc-controlled PDS endpoint); text publishing + native `@handle` mention facets wired 2026-12-10 (UC-05 continuation: `BlueskyPublisher` via `POST <pds>/xrpc/com.atproto.repo.createRecord`, deterministic rkey from the idempotency key so retried writes dedupe provider-side, 300-char conservative limit); media wired 2026-12-10 (UC-13 Bluesky slice: `POST /xrpc/com.atproto.repo.uploadBlob` per image + `app.bsky.embed.images` embed with alt text, max 4 images, 1 MB each, no source-fetch import); UNKNOWN reconciliation wired 2026-12-10 (UC-07 Bluesky slice: idempotent replay of the frozen payload — the deterministic rkey makes the PDS dedupe provider-side)** | P1; rich-text facets/DID mentions (wired for text), current limits |
| Mastodon | Instance REST API and instance-specific authorization — **connect + read-only probe wired 2026-12-01 (UC-02 second slice: pasted `<instance-host> <access-token>`, `verify_credentials`, SSRF-validated instance host via the shared host rules); text publishing + native `@user@instance` mentions wired 2026-12-01 (UC-05 continuation: `POST /api/v1/statuses` with `Idempotency-Key`, 500-char conservative limit); media wired 2026-12-01 (UC-13 Mastodon slice: `POST /api/v2/media` direct upload, max 4 images, alt text as `description`; no source-fetch import); UNKNOWN reconciliation wired 2026-12-01 (UC-07: idempotent replay of the frozen payload with the same `Idempotency-Key`); token refresh wired 2026-12-11 (UC-02 fifth slice: `grant_type=refresh_token` on health-check rejection, sealed refresh material in Flyway V24 `oauth_refresh`)** | P1; instance capabilities; account identity includes instance |
| Telegram channel/group | Bot API, bot connection plus separate chat destinations | P1; message/caption/album limits, bot rights, verified edit/delete |
| LinkedIn personal | Posts API with approved member permissions — **connect + read-only probe wired 2026-12-11 (UC-02 sixth slice: pasted `<access-token>`, verified via `GET /v2/me` on the fixed API base, member id as principal, base host SSRF-validated, token only in the Authorization header); text publishing wired 2026-12-11 (UC-05 third slice: `LinkedInPublisher` via `POST /v2/ugcPosts` with the author URN `urn:li:person:<id>` as the destination id, 3000-char conservative limit; media and UNKNOWN reconciliation not yet wired — fail closed)** | P1 required; member author identity/access, direct image upload and posting |
| LinkedIn organization page | Posts API and permitted organization discovery — **same gate wired 2026-12-11; `page` destinations use the author URN `urn:li:organization:<id>` as the destination id (app approval/page role still provider-side); text publishing wired 2026-12-11 (UC-05 third slice, same publisher); media and UNKNOWN reconciliation not yet wired — fail closed** | P1 required; app approval/page role, distinct page authors and direct image uploads; several pages can share one local connection |
| X | User-context posting and current media upload API | P3; developer access/cost, weighted length, quotas, verified operations |
| Instagram | Official publishing API for eligible accounts | P3; login product, scopes/formats/captions; verify platform import and independence from temporary sources |
| Threads | Official publishing API | P3; platform import from temporary URLs, readiness/source expiry, length/quota rules and token lifecycle |
| Facebook Page | Page API after permissions verification | Optional P4; explicit page identity, app access, media rules |
| Personal WhatsApp Status | Unofficial bridge not yet selected | Optional P4 feasibility only; no promised REST contract or Status support |
| Signal | Unofficial signal-cli-based bridge | Optional P4; messages and stories are separate capabilities |

**WhatsApp Business is excluded:** no Cloud API, Business OAuth/onboarding, Business messaging, or Business credential type. No audience-substitution or bulk messaging workflow. This boundary is enforced in code since 2026-11-17 (UC-14 slices 1–5): `ExperimentalPlatforms` rejects every `whatsapp*business*` key outright and gates `whatsapp-status`/`signal` behind `APP_EXPERIMENTAL_ENABLED` plus a dated feasibility record (`APP_EXPERIMENTAL_FEASIBILITY_<PLATFORM>`, validated fail-closed at startup) plus a wired bridge adapter, so no Business mode can ever be offered as a substitute and no unproven target is ever shown available; since slice 4, an experimental bridge whose health is not `OK` blocks its dependent deliveries (redacted `BLOCKED` attempt → `NEEDS_REVIEW` before any credential is decrypted, official targets unaffected) and the history list/detail render the permanent label next to experimental deliveries; since slice 5 the locally protected pairing/setup path lives at `/w/{slug}/experiments` (owner login + CSRF on the loopback-only deployment — no public pairing UI), with `PlatformProbe.startPairing()` fail-closed by default and the pair action returning only sanitized credential-free instructions while persisting nothing until a real bridge lands.

Initial-release support must include both LinkedIn destination kinds alongside Bluesky, Mastodon and Telegram. Every publication stays inside its owning workspace/account set.

Published images are stored by the platform. Prefer direct uploads; the owner permits temporary import URLs only. Integration tests must revoke the import source after confirmed ingestion and verify that the platform post/image still works. No permanent source hosting is offered. See [ADR-008](../adr/ADR-008-app-origin-and-platform-media.md).

## Primary references and limits

### LinkedIn onboarding status

The owner confirms administering LinkedIn pages and nominates [42talents](https://www.linkedin.com/company/42talents/) as the organization/page for app onboarding, but has no developer apps or API access configured. Page administration and nomination are not evidence of legal-organization eligibility, super-admin app verification, app approval or granted API scopes. Both personal and company-page publishing remain required and unverified.

For personal publishing, investigate the [Share on LinkedIn](https://learn.microsoft.com/en-us/linkedin/consumer/integrations/self-serve/share-on-linkedin) product. For company-page access, the current [Community Management review requirements](https://learn.microsoft.com/en-us/linkedin/marketing/community-management-app-review) require a registered legal organization/commercial use case, verified business details/email, website/privacy policy and verification by the associated page's super admin. Confirm the legal entity, business email, website/privacy policy and required verification for the nominated 42talents application during guided setup; page-admin confirmation alone does not establish those details. This nomination does not select 42talents as a publishing destination in any workspace.

Plan the registration paths separately: the current [Community Management overview](https://learn.microsoft.com/en-us/linkedin/marketing/community-management/community-management-overview) says Development-tier requests use a new app without other API products. Do not blindly enable Share on LinkedIn on that same prospective app first. Recheck the onboarding requirements in the portal before registration. Setup will be guided with the owner; no registration, access approval, identity mapping or live test is claimed here. Use the Posts/Images references below for the intended adapter contract rather than copying legacy endpoint examples from an onboarding guide.

### Provider API references

Telegram channel/group behavior must follow its [Bot API](https://core.telegram.org/bots/api). LinkedIn author URNs, commentary, and operations follow the [Posts API](https://learn.microsoft.com/en-us/linkedin/marketing/community-management/shares/posts-api); UGC posts are capped at 3000 characters (the adapter uses this conservative catalog value); do not derive a universal mention identity from a profile URL or OpenID subject. LinkedIn image transfer follows the [Images API](https://learn.microsoft.com/en-us/linkedin/marketing/community-management/shares/images-api), including person/organization ownership. The [Meta Threads collection](https://www.postman.com/meta/threads/documentation/dht3nzz/threads-api?entity=request-34203612-b4339073-a559-4e15-9ffe-974d6f0451ec) documents image import from a public URL. Signal bridge evaluation starts from its [upstream project](https://github.com/bbernhard/signal-cli-rest-api); a message endpoint is not proof of story support.

These references guide verification, not a complete certification of every row. Do not copy consumer product limits into bot/API specs or claim a blanket verification date.

## Required record before enabling a target

Each implementation must have a setup guide and dated record containing:

1. Upstream docs, current supported API version, verification date, destination kind, and adapter version.
2. App registration, account eligibility, scopes, reviews, costs, callback/webhook configuration.
3. Stable identity and host/instance/page/chat scope; second same-platform account and shared-connection destination isolation.
4. Content/media/alt-text support, exact counting algorithms, formatting/mention encoding, quotas, temporary import lifetime where required, and platform-owned image persistence after source revocation.
5. Verified create/edit/delete operations and restrictions. Unknown actions remain disabled; no inferred generic endpoint.
6. Token expiry/refresh/reconnect behavior; actual account/connection/provider-app/instance quota scopes.
7. Provider idempotency, staged-upload recovery, ambiguous-write reconciliation, external reference/URL derivation.
8. Mock contracts plus authorized live tests of text, images, limits, mentions, failures, and identity. Record outstanding gaps.

Use current supported API versions per provider release policy; the library [technology policy](../technologies.md) does not override provider API deprecation/access rules. App self-fetch checks local routing only; provider fetch or external probes supply separate evidence.
