# 9. Architecture decisions

Decisions are recorded where they are made — in the code and its comments, in commit
history, and in this document tree — instead of in a separate decision register. The
standing decisions are summarized here.

| Decision | Scope |
|---|---|
| Stateless platform strategies | One strategy set per platform (probe, publisher, reconciler, remote actor, text rules) behind registries |
| Latest stable Spring Boot/Java monolith | Thymeleaf + HTMX server-rendered UI |
| Layered overrides and reviewed destination payloads | Draft → revision → per-destination preview → explicit approval |
| Workspace-scoped editorial and publishing domain | Every lookup workspace-scoped; foreign ids fail closed |
| One owner login with workspace authorization | Built-in login, CSRF protection, session rotation |
| Provider-specific OAuth and pasted credentials | Only wired, verified credential modes are ever offered |
| Encrypted workspace secrets with externally supplied keys | Env-supplied key; sealed ciphertext in the database |
| HTTPS origin, private sources and platform-hosted images | Media stays private; direct upload preferred over import URLs |
| PostgreSQL for tenant data and durable work | Sidecar in the Compose stack |
| Feasibility policy for unofficial targets | Gated behind opt-in plus a dated feasibility record; never a support claim |
| Telegram channel and group announcements | Bot API adapter with albums and captions |
| Buildpacks images and one multi-architecture Compose stack | Single-host NAS deployment |
| One-owner installations and workspace-local account sets | Multi-workspace tenancy with strict isolation |
| Optional AI assistance before human approval | AI output is untrusted; it never publishes or schedules on its own |
| Immutable approval, durable delivery, uncertain outcomes | Publication lifecycle, idempotency keys, reconciliation |
| Owner-approved timing, media, retention, AI and dispatch-pause policies | Operational and editorial policies |
