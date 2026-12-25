package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;

/**
 * Result of one successful {@link AiDispatchService#dispatch}: the suggestion text
 * rendered as untrusted content plus the provenance row fields for display — model
 * prompt-template version, base post/version binding, and the reserved/actual cents.
 * Acceptance into a new revision is a later slice; this outcome has no publishing
 * authority.
 */
public record AiDispatchOutcome(Long requestId, AiAction action, String model, String promptTemplateVersion,
		String suggestionText, int reservedCents, int actualCents, OffsetDateTime createdAt, Long basePostId,
		Long baseVersion, Long suggestionId) {
}
