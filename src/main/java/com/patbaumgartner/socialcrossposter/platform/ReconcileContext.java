package com.patbaumgartner.socialcrossposter.platform;

import java.util.List;

/**
 * Explicit context for one provider reconciliation read (UC-07, ADR-001): the decrypted
 * credential, the destination's provider resource id, the exact frozen payload text, the
 * workspace-scoped idempotency key and — UC-07 Mastodon slice — the approved attached
 * images resolved from the private library, so an idempotent replay can resend exactly
 * the frozen payload. Implementations must be stateless — no workspace, token or session
 * state in the bean.
 */
public record ReconcileContext(String credential, String targetId, String text, String idempotencyKey,
		List<MediaAttachment> media) {

	public ReconcileContext {
		media = media == null ? List.of() : List.copyOf(media);
	}

	/** Text-only reconciliation payload. */
	public ReconcileContext(String credential, String targetId, String text, String idempotencyKey) {
		this(credential, targetId, text, idempotencyKey, List.of());
	}

}
