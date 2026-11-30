/**
 * AI content assistance (UC-16, ADR-014, ADR-016). The first slice stores the
 * per-workspace AI configuration (opt-in, model, processing region, spending cap, sealed
 * API credential) fail-closed: AI stays disabled until all of them are configured, and an
 * archived workspace cannot change them (UC-15 step 6 guard via
 * {@link com.patbaumgartner.socialcrossposter.workspace.WorkspaceService#assertActive}).
 * Provider calls, the suggestion workflow and acceptance into new revisions are later
 * slices; nothing here has publishing authority.
 */
package com.patbaumgartner.socialcrossposter.ai;
