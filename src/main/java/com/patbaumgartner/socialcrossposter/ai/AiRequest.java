package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/**
 * One AI assistant request (Flyway V21, UC-16 second slice, ADR-014): provenance
 * (workspace, action, base post/version, prompt-template version, model) plus the budget
 * reservation ({@code reserved_cents}) and the reconciled {@code actual_cents}.
 * Prompt/response bodies are never stored. Status lifecycle: RESERVED → DISPATCHED →
 * COMPLETED | FAILED (provider clearly rejected; actual 0) | UNKNOWN (outcome unknown;
 * the conservative reservation stays consumed, actual NULL).
 */
@Table("ai_request")
public record AiRequest(@Id @Column("id") Long id, @Column("workspace_id") Long workspaceId,
		@Column("action") String action, @Column("base_post_id") Long basePostId,
		@Column("base_version") Long baseVersion, @Column("prompt_template_version") String promptTemplateVersion,
		@Column("model") String model, @Column("status") String status, @Column("reserved_cents") int reservedCents,
		@Column("actual_cents") Integer actualCents, @Column("created_at") OffsetDateTime createdAt,
		@Column("completed_at") OffsetDateTime completedAt) {

}
