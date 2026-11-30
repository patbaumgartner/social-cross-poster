/**
 * AI content assistance (UC-16, ADR-014, ADR-016). The first slice stores the
 * per-workspace AI configuration (opt-in, model, processing region, spending cap, sealed
 * API credential) fail-closed: AI stays disabled until all of them are configured, and an
 * archived workspace cannot change them (UC-15 step 6 guard via
 * {@link com.patbaumgartner.socialcrossposter.workspace.WorkspaceService#assertActive}).
 * The second slice adds the dispatch core ({@link AiDispatchService}): a bounded,
 * stateless provider call through the {@link AiProvider} port with budget
 * reserve/reconcile on the V21 {@code ai_request} provenance rows. The suggestion/diff
 * display and acceptance into new revisions are later slices; nothing here has publishing
 * authority.
 */
package com.patbaumgartner.socialcrossposter.ai;
