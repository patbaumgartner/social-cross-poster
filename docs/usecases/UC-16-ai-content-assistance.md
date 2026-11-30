# UC-16 — Write, review, correct, and translate with AI

- **Actor:** Owner; external AI provider
- **Trigger:** Explicit assistant action in a draft or remote-edit editor
- **Preconditions:** Active workspace; AI opt-in/key/model configured; processing region and spending cap explicitly agreed and configured
- **Related decisions:** ADR-003, ADR-014, ADR-016

## Main flow

1. Choose “Write from brief”, “Review”, “Correct spelling/grammar”, “Improve clarity/tone”, “Shorten”, “Translate”, or “Suggest variants”.
2. Select default/platform/destination text, language, and allowed workspace brand/factual context. Show the selected content to be sent outside the NAS.
3. Reserve estimated usage budget and send a bounded server-side request associated with workspace, base revision/version, action, and prompt-template version.
4. Display suggestions/findings beside the original with a diff. Highlight altered factual anchors, dates/names/URLs, invalid mention tokens, and unverified claims.
5. Accept selected edits into a new revision, or reject. Acceptance validates tokens and checks the base version before saving.
6. Re-run destination previews. Publishing/scheduling still requires separate human confirmation (UC-05/10).

## Alternative flows

- AI disabled, budget exceeded, model unavailable, or provider timeout: keep the draft intact and permit manual writing/publishing.
- Another tab changed content: reject stale application and offer fresh comparison; never silently overwrite.
- Translation/variants can populate explicit platform/destination overrides, including two accounts of the same platform.
- Malformed or hostile model output is escaped and treated as content, never executable HTML/instructions or a tool call.
- Image interpretation is outside text-only v1. Alt-text suggestions based on an owner's description still need human review.
- Canceling a local request does not promise remote cancellation or no charge. Retain conservative usage reservations when outcome is uncertain.
- A remote edit uses the action revision rather than rewriting the original published payload.

## Postconditions and UI

AI suggestions have no publishing authority. Accepted changes retain provenance and undo through revisions; unaccepted suggestions expire according to workspace policy (default seven days). Review improves editorial quality but does not certify facts or link safety. Explain API credentials, provider retention, and usage estimates in settings.

## Review log

- 2026-11-13 — Reviewed against ADR-003, ADR-014 and ADR-016. Bounded server-side requests with workspace/base-version binding, human acceptance into a new revision, no publishing authority and base-version checks match ADR-014; the processing-region and spending-cap preconditions are owned by ADR-016 and were added to the related decisions. No behavior change.
- 2026-11-30 — First slice implemented (the precondition "AI opt-in/key/model configured; processing region and spending cap explicitly agreed and configured", closing the UC-15 step 2 deviation): schema change via Flyway **V20** — seven new `workspace` columns (`ai_enabled` BOOLEAN NOT NULL DEFAULT FALSE, `ai_model`, `ai_region`, `ai_budget_cents`, `ai_secret_cipher`, `ai_secret_nonce`, `ai_secret_key_id`). The new `ai.AiSettingsService` behind `POST /w/{slug}/settings/ai` on the settings page stores the per-workspace AI configuration fail-closed: enabling requires opt-in + model + processing region + spending cap + API key all present (ADR-016 — never inferred from the owner's location or subscription), a blank key field keeps the stored sealed key, and the key is sealed AES-256-GCM with AAD `<slug>:ai:api-key` (ADR-007), never rendered back, logged or exported (the secret-free export redacts the `ai_secret_*` columns by name). `AiSettingsService.isEnabled` is the single enabled-check; archived workspaces are blocked by the UC-15 step 6 guard (`WorkspaceService.assertActive`). No provider call, suggestion workflow or acceptance into a revision exists yet — main flow steps 1–6 remain planned. Flyway is V1–V21. 440/440 tests green.
- 2026-11-30 — Second slice implemented (main flow steps 1–3: dispatch core): schema change via Flyway **V21** — `ai_request` provenance + budget rows (workspace, action, base post/version, prompt-template version, model, status RESERVED/DISPATCHED/COMPLETED/FAILED/UNKNOWN, reserved/actual cents; prompt/response bodies never stored; exported via the workspace whitelist, no secret columns). New `AiDispatchService` with the `AiProvider` port and the initial OpenAI Responses implementation (`ResponsesAiProvider`: deployment-configured endpoint only — `APP_AI_ENDPOINT`, never user input, arc42 §8; Bearer key opened from the sealed store solely for the call, never logged; stateless `store:false`; bounded input 20k chars, max output tokens, 30s timeout, one open request per workspace). Fail-closed guard chain: unknown slug, archived (UC-15 step 6), not fully enabled (ADR-016), deployment-pinned region mismatch, unknown action, blank/over-long text, bad language, foreign base post, concurrency bound, spending-cap exhaustion. Flow: reserve estimated max cost (documented 60 cents/1k tokens assumption — estimates are not provider billing) → dispatch → reconcile COMPLETED with reported usage (conservative reservation when unreported), FAILED with actual 0 on clear 4xx, UNKNOWN keeping the reservation on timeout/5xx. Web: `GET /w/{slug}/ai` form + `POST /w/{slug}/ai/run` behind owner login + CSRF render the suggestion as untrusted text with provenance (model, template version, base post/version, reserved/actual cents); failures flash a sanitized error and the draft is untouched. The content export includes `ai_request`. Flyway is V1–V21. 458/458 tests green. Remaining: suggestion list/diff beside the original (step 4), acceptance into a new revision with base-version check (step 5), stale-base rejection, destination previews re-run.
