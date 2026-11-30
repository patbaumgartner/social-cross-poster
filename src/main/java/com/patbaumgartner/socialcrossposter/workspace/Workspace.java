package com.patbaumgartner.socialcrossposter.workspace;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/**
 * A workspace is the logical tenant/account-set boundary of one installation (ADR-013).
 * The owner can open every workspace; services still verify resource ownership per
 * request. {@code languages} (csv of language tags) and {@code brandVoice} are the
 * workspace profile (Flyway V16, UC-15 third slice); {@code eventFacts} and
 * {@code eventLinks} (csv of http(s) URLs) are the protected event anchors (Flyway V17,
 * UC-15 fourth slice) — all nullable, NULL means unset. {@code notifySnippets} is the
 * notification payload default (Flyway V18, UC-15 fifth slice): FALSE (the default) keeps
 * external notification payloads redacted, TRUE opts in to a bounded post-text snippet
 * (UC-12 alternative flow 4). {@code archived} (Flyway V19, UC-15 seventh slice, main
 * flow step 6) blocks new publication, scheduling and AI assistance while the workspace
 * is archived; {@code archivedAt} records when the owner archived it (NULL when active).
 * The {@code ai*} components (Flyway V20, UC-16 first slice, ADR-014/ADR-016) are the
 * workspace AI configuration: {@code aiEnabled} is the opt-in and AI stays disabled until
 * opt-in + model + processing region + spending cap + sealed API credential are all set;
 * the credential is stored sealed (ADR-007) in
 * {@code aiSecretCipher}/{@code aiSecretNonce}/ {@code aiSecretKeyId}, NULL when no key
 * is stored. The content export redacts the secret columns by name.
 */
@Table("workspace")
public record Workspace(@Id @Column("id") Long id, @Column("slug") String slug, @Column("label") String label,
		@Column("color") String color, @Column("timezone") String timezone,
		@Column("created_at") OffsetDateTime createdAt, @Column("languages") String languages,
		@Column("brand_voice") String brandVoice, @Column("event_facts") String eventFacts,
		@Column("event_links") String eventLinks, @Column("notify_snippets") boolean notifySnippets,
		@Column("archived") boolean archived, @Column("archived_at") OffsetDateTime archivedAt,
		@Column("ai_enabled") boolean aiEnabled, @Column("ai_model") String aiModel,
		@Column("ai_region") String aiRegion, @Column("ai_budget_cents") Integer aiBudgetCents,
		@Column("ai_secret_cipher") String aiSecretCipher, @Column("ai_secret_nonce") String aiSecretNonce,
		@Column("ai_secret_key_id") String aiSecretKeyId) {

	/**
	 * Convenience constructor for rows without a configured profile (V1-era rows and
	 * freshly created workspaces): languages/brand voice/event anchors are unset,
	 * snippets are opted out, the workspace is active and AI is disabled with no key.
	 */
	public Workspace(Long id, String slug, String label, String color, String timezone, OffsetDateTime createdAt) {
		this(id, slug, label, color, timezone, createdAt, null, null, null, null, false, false, null, false, null, null,
				null, null, null, null);
	}

	/**
	 * Convenience constructor with the profile set but no event anchors (V16-era rows).
	 */
	public Workspace(Long id, String slug, String label, String color, String timezone, OffsetDateTime createdAt,
			String languages, String brandVoice) {
		this(id, slug, label, color, timezone, createdAt, languages, brandVoice, null, null, false, false, null, false,
				null, null, null, null, null, null);
	}

	/**
	 * Convenience constructor with profile and event anchors but no notification default
	 * (V17-era rows).
	 */
	public Workspace(Long id, String slug, String label, String color, String timezone, OffsetDateTime createdAt,
			String languages, String brandVoice, String eventFacts, String eventLinks) {
		this(id, slug, label, color, timezone, createdAt, languages, brandVoice, eventFacts, eventLinks, false, false,
				null, false, null, null, null, null, null, null);
	}

	/**
	 * Convenience constructor up to the archive flag (V19-era rows): AI is disabled with
	 * no key stored.
	 */
	public Workspace(Long id, String slug, String label, String color, String timezone, OffsetDateTime createdAt,
			String languages, String brandVoice, String eventFacts, String eventLinks, boolean notifySnippets,
			boolean archived, OffsetDateTime archivedAt) {
		this(id, slug, label, color, timezone, createdAt, languages, brandVoice, eventFacts, eventLinks, notifySnippets,
				archived, archivedAt, false, null, null, null, null, null, null);
	}

}
