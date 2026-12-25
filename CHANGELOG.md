# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.1.0-SNAPSHOT] - 2026-12-11

### Added

- **P0 Foundation**: Latest stable tech stack, Buildpacks/Compose, DB/migrations, owner login, workspace/account/secret storage
- **P1 Editorial & Publishing**: Drafts/media/contacts/overrides, optional AI, previews/approval, durable post-now/history
- **P2 Reliable v1 Operations**: One-time schedules, post duplication, safe retry, verified edit/delete, notifications, archive/export, restore
- **Platforms**: Bluesky, Mastodon, Telegram, LinkedIn (personal + company page)
- **OAuth**: Authorization-code flows with token refresh support
- **Media**: Private library with metadata-stripped derivatives, direct uploads, import grants
- **AI Assistance**: OpenAI Responses API integration, budgeted dispatch, explicit acceptance lifecycle
- **Archive/Export**: Secret-free workspace export and archive/reopen functionality

### Security

- Encrypted secrets with externally supplied keys
- CSRF protection on all state-changing operations
- Workspace-scoped tenancy with fail-closed isolation
- No credential leakage in logs or error messages

### Documented

- arc42 architecture documentation (12 sections)
- Technology baseline and update policy
- Integration catalog with platform verification records
- Operations and recovery procedures

### Known Limitations

- P3 platforms (X, Instagram, Threads) not yet implemented
- P4 platforms (Facebook Pages, WhatsApp Status/Signal) future work
- No pre-built Docker image published yet
- Single owner per installation (no multi-user support)
