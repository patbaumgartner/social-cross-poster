package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/**
 * One persisted AI suggestion (Flyway V22, UC-16 third slice, ADR-014): the assistant
 * output of a completed {@code ai_request}, bound to the base post/version it was
 * computed against. Status lifecycle: PENDING (until {@code expires_at}, default 7 days —
 * unaccepted suggestions expire) → ACCEPTED (with {@code newRevisionId}) | REJECTED |
 * EXPIRED. Acceptance is explicit, human, and creates a NEW immutable revision via the
 * base-version guard; the draft is never silently overwritten.
 */
@Table("ai_suggestion")
public record AiSuggestion(@Id @Column("id") Long id, @Column("workspace_id") Long workspaceId,
		@Column("ai_request_id") Long aiRequestId, @Column("base_post_id") Long basePostId,
		@Column("base_version") Long baseVersion, @Column("action") String action,
		@Column("suggestion_text") String suggestionText, @Column("status") String status,
		@Column("created_at") OffsetDateTime createdAt, @Column("expires_at") OffsetDateTime expiresAt,
		@Column("decided_at") OffsetDateTime decidedAt, @Column("new_revision_id") Long newRevisionId) {

}
