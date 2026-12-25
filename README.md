# Social Cross-Poster

[![CI](https://github.com/patbaumgartner/social-cross-poster/actions/workflows/ci.yml/badge.svg)](https://github.com/patbaumgartner/social-cross-poster/actions/workflows/ci.yml)
[![Dependency Review](https://github.com/patbaumgartner/social-cross-poster/actions/workflows/dependency-review.yml/badge.svg)](https://github.com/patbaumgartner/social-cross-poster/actions/workflows/dependency-review.yml)
[![Dependabot](https://img.shields.io/badge/dependabot-enabled-025E8C?logo=dependabot)](https://github.com/patbaumgartner/social-cross-poster/security/dependabot)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

A self-hosted application for writing, reviewing, and publishing content across several brands and social accounts. Inspired by [crosspost](https://github.com/humanwhocodes/crosspost), with a browser UI and a Docker Compose deployment for a NAS.

**Status:** all P0–P2 features implemented 2026-11-14…2026-12-11 (635/635 tests green): owner login and workspace picker; workspace-scoped accounts, destinations, contacts and mention previews for Bluesky, Mastodon, Telegram and LinkedIn (personal + company page), with OAuth authorization-code flows and token refresh where providers support them; immutable drafts/revisions with per-destination previews, layered overrides and explicit approval; idempotent post-now submissions with SUCCESS/FAILED/UNKNOWN classification; durable retry jobs with bounded backoff and UNKNOWN reconciliation; read-only publication history; guarded remote edit/delete on confirmed deliveries; draft restore with a version-conflict guard; one-time schedules with explicit timezone and owner-resolved DST handling; same-workspace post duplication; failure notifications (in-app events, signed webhooks, SMTP, rate-limited outage summaries); a private media library with metadata-stripped derivatives, direct uploads and import grants; experimental-target gating; workspace creation, settings, profile, protected event facts/links, secret-free export and archive/reopen; optional AI assistance with budgeted dispatch and an explicit-accept suggestion lifecycle. P3 (X, Instagram, Threads) and P4 (Facebook Pages, WhatsApp Status/Signal feasibility) remain roadmap. A Compose baseline (`docker-compose.yml`, app + private PostgreSQL) exists, but no release image is published yet, so there is no packaged quick start.

## One owner per installation, several account sets

Each person runs their own installation with one owner login. **Private**, **socrates-ch**, **Voxxed Days Zurich**, and **Voxxed Days Ticino** are separate workspaces (tenants/account sets) within that installation.

Each workspace owns accounts, contacts, drafts, media, history, schedules, notification channels, and AI settings. Connect multiple accounts of the same platform, including several Mastodon identities, LinkedIn personal profiles and company pages, or Telegram channels.

A post publishes only to selected accounts within its workspace. Posts in Private stay within the Private account set; no publishing action spans workspaces and there is no cross-workspace copy or campaign workflow. Workspace separation does not determine the public/private visibility of the resulting platform post: its actual audience is shown in the destination preview.

## Intended workflow

1. Choose a workspace and write a draft with text and up to four still images with meaningful alt text.
2. Optionally ask the **AI assistant (ChatGPT-style, via the OpenAI API)** to write, review, correct, shorten, translate, or suggest variants using that workspace's language and brand voice.
3. Compare suggestions and accept changes explicitly.
4. Select workspace-local destinations and review the exact identity, audience, text, mentions, and images for each.
5. Publish now or approve a one-time schedule. To send similar content again, duplicate it into a separate draft in the same workspace and schedule that post individually.

AI never publishes or schedules. Manual editing and publishing remain available without AI. There are no recurring posts or automatic repeat rules.

## Platform scope

The initial delivery includes **Bluesky, Mastodon, Telegram channel/group posts, LinkedIn personal profiles, and LinkedIn company pages**. LinkedIn page access and required app permissions must be proven before the initial release is complete.

X, Instagram, and Threads follow through the [integration catalog]. Facebook Pages are optional later work; no provider access for them is certified yet.

**WhatsApp Business is not supported:** no Cloud API, Business onboarding, messaging, or OAuth. Personal WhatsApp Status and Signal remain separate optional unofficial feasibility work.

## Images and architecture

Published images must be stored by the destination platform. The app keeps private source files for drafts, previews, scheduling, and retries; it does not serve permanent public images or insert its own image URLs into published posts.

Use a Spring Boot/Java monolith with Thymeleaf + HTMX, PostgreSQL, workspace-scoped private storage, and a durable publishing queue. Approved revisions and delivery attempts remain auditable. Credentials are encrypted with keys supplied outside the database. Follow the [latest stable technology baseline] and Cloud Native Buildpacks/Paketo image policy.

Source repository: [patbaumgartner/social-cross-poster](https://github.com/patbaumgartner/social-cross-poster).

## Development

Requires Java 27. The Maven Wrapper is pinned with a checksum.

```sh
# Fail-closed owner login: generate an adaptive hash, e.g.
# htpasswd -bnBC 10 "" "your-password" | cut -d: -f2 # -> $2a$10$...
export APP_USER=owner
export APP_PASSWORD_HASH='{bcrypt}$2a$10$...'
# Fail-closed workspace secret encryption key: 32 random bytes,
# base64-encoded. Generate once: openssl rand -base64 32
export APP_SECRETS_KEY="$(openssl rand -base64 32)"
export APP_SECRETS_KEY_ID=v1
# Public base URL of this deployment (browser + provider reachable); the OAuth
# redirect URI is <base>/oauth/callback. Started grants expire after APP_OAUTH_GRANT_TTL.
export APP_OAUTH_PUBLIC_BASE_URL=http://localhost:8080
export APP_OAUTH_GRANT_TTL=10m
# Optional — LinkedIn OAuth connect needs a pre-registered app (LinkedIn Developer
# Portal, redirect URL <base>/oauth/callback); without these the start fails closed:
# export APP_OAUTH_LINKEDIN_CLIENT_ID=...
# export APP_OAUTH_LINKEDIN_CLIENT_SECRET=...
./mvnw clean verify # format check + build + tests (H2 in PostgreSQL mode)
./mvnw spring-boot:run # serves:8080; actuator/health on:8081
```

Deploy baseline (no published image yet): `cp.env.example.env`, fill it in, then
`docker compose up -d` — see [docs/operations/README.md].

## Documentation

- [Product plan and delivery gates]
- [Latest technology versions and Buildpacks policy]
- [Critical review and additional ideas]
- [arc42 architecture]
- [Integration catalog]
- [Operations and recovery]

## Community

- [Contributing](CONTRIBUTING.md)
- [Code of conduct](CODE_OF_CONDUCT.md)
- [Security policy](SECURITY.md)
- [Support](SUPPORT.md)

## License

Licensed under the [Apache License 2.0](LICENSE).
