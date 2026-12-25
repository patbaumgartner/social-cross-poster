# UC-01 — Log in and enter a workspace

- **Actor:** Owner
- **Trigger:** Open the application
- **Preconditions:** Owner credentials configured; deployment reachable over HTTPS
- **Related decisions:** ADR-005, ADR-008, ADR-013

## Main flow

1. Authenticate through the built-in login; rotate the session and apply CSRF protection.
2. Show the workspace picker or the last accessible workspace, clearly labeled.
3. Enter that workspace's dashboard. Every link/form carries explicit workspace context.
4. Logout invalidates the session.

## Alternative flows

- Wrong credentials show a generic error and throttling; missing bootstrap credentials prevent startup.
- Session expiry preserves a recoverable workspace draft; reauthentication never submits a publication automatically.
- A stale URL to an archived/missing workspace offers a safe picker without selecting another workspace's resources.
- Separate tabs may use different workspaces; changing one must not retarget the other.

## Postconditions and UI

An authenticated session exists; workspace access is checked independently on each operation. The owner can manage all v1 workspaces, but content queries remain scoped. No long-lived remember-me in v1. Show the workspace name/color persistently, with accessible text labels.

## Review log

- 2026-11-13 — Reviewed against ADR-005, ADR-008 and ADR-013. Session rotation, CSRF and fail-closed startup without bootstrap credentials match ADR-005; the HTTPS deployment precondition is owned by ADR-008 and was added to the related decisions. No behavior change.
- 2026-11-14 — **Implemented.** Form login at `/login` (Thymeleaf + HTMX shell), env-only owner credentials `APP_USER`/`APP_PASSWORD_HASH` with fail-closed startup, DelegatingPasswordEncoder adaptive hashes, CSRF on all mutations (meta-tag + `htmx:configRequest` header), session fixation migration, logout invalidation, in-memory throttle (5 failures / 15 min per username@IP → `/login?locked`), CSP `default-src 'self'` with `frame-ancestors 'none'`, actuator on separate loopback port 8081 behind a permit-all `@Order(1)` chain. Workspace picker lists all workspaces; `/w/{slug}/dashboard` fails closed to the picker for unknown slugs. Verified by `SecurityFlowTest` (8 tests) + `OwnerAccountConfigTest` (2 tests), all green, plus a live curl smoke run (login → picker → dashboard → logout) and `GET :8081/actuator/health → {"status":"UP"}`.
- 2026-12-11 — **Responsive UI slice.** Every page already carried `viewport width=device-width`; the shell is now responsive and more accessible: the topbar links live in a semantic `<nav aria-label="Primary">` landmark and the bar wraps (`flex-wrap`) instead of overflowing on narrow screens; controls meet WCAG 2.5.8/2.5.5 touch-target sizes (24px, 44px on coarse pointers) with 1rem font on inputs so mobile browsers don't zoom on focus; visible `:focus-visible` rings (light on the dark bar); `overflow-wrap` rules keep long tokens/URLs inside their box down to 320 CSS px without page-level sideways scroll; tables are wrapped by `app.js` (on load and after every `htmx:afterSwap`) into a horizontally scrollable, keyboard-focusable `role="region"` wrapper with a sticky header row, so wide tables never break the page layout; narrow screens (`max-width: 40rem`) get compacted cards/padding; `forced-colors` keeps badges distinguishable without color alone; headings use `text-wrap: balance`. All CSP-safe (`script-src 'self'`, no eval — ADR-002). 634/634 tests green (`UiLayoutTest` 5: viewport meta on the login page, primary nav landmark on a workspace page, responsive rules served in `app.css`, table-wrapper logic served in `app.js`, and a guard that no rendered page or served asset exposes internal UC/ADR identifiers).
- 2026-12-11 — **No internal identifiers in the UI.** All UC-/ADR- labels were removed from rendered pages (Thymeleaf templates), the served `app.js` comments, and every user-facing message string in the controllers/services (flash errors, preview blockers, probe messages). The identifiers remain only in the Markdown documentation and Java source comments, where `scripts/check-docs.py` (CI Docs gate) requires all 16 UC and 16 ADR references to stay linked. `UiLayoutTest.renderedPagesNeverExposeInternalIdentifiers` walks the main workspace pages and asserts the HTML contains neither `UC-` nor `ADR-`.
- 2026-12-25 — **Visual redesign.** The shell moved from a stark, utilitarian look to a calm design system: soft indigo accent tokens, a frosted sticky top bar with a gradient brand mark and pill navigation, soft-shadow cards, refined buttons/inputs with focus rings, semantic alerts, polished tables with hover states, and a branded login header ("One draft, every channel."). Previously unstyled components (contacts, avatars, mention autocomplete, destination previews, blockers, AI output, diffs, fieldsets, empty/muted states) now have first-class styles, so every page renders coherently instead of falling back to browser defaults. All responsive, touch-target, focus and forced-colors guarantees from the 2026-12-11 slices are preserved; system fonts only, so the CSP and the offline NAS deployment are unaffected. `UiLayoutTest` gains design-system and login-brand guards.
