# 4. Solution strategy

| Requirement | Strategy |
|---|---|
| Several account sets in one owner’s installation | Strictly workspace-local records/queries/jobs and publishing; independent connections/destinations |
| Browser editing on a NAS | Spring Boot monolith; Thymeleaf + current HTMX |
| Write once, vary by account | Default → platform → destination overrides; shared deterministic previews |
| AI preparation before publication | Isolated optional editorial API; diff, accept, revalidate, approve |
| Heterogeneous provider APIs | Stateless adapter/transport strategies with explicit context/capabilities |
| Restart-safe, duplicate-aware delivery | Immutable approved payloads, durable queue, leases, idempotency, UNKNOWN reconciliation |
| Relational isolation and individual schedules | PostgreSQL constraints, one publication per schedule, short claims outside network calls |
| Similar announcements at different times | Independent copied drafts in the same workspace, fresh approval and one-time schedule |
| Provider onboarding | Verified OAuth/token modes; state bound to originating workspace |
| Public HTTPS operation | Built-in login, narrow callback/webhook exceptions, trusted proxy handling |
| Secrets and backups | Authenticated encryption, separate keys, isolated restore drill |
| Platform-owned published images | Direct upload first; temporary import grants where required; source revocation cannot break the platform image |
| Telegram announcements | Explicit bot connections and channel/group destinations |
| Optional unofficial integrations | Personal Status/Signal feasibility, separate sessions, disabled by default |
| Current releases and portable images | Latest stable inventory; Buildpacks per architecture, tested OCI index |

The implementation proves one complete editorial/publication path before broadening integration count. Optional providers and experiments cannot weaken workspace, approval, or recovery rules.
