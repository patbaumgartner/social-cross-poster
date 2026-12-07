package com.patbaumgartner.socialcrossposter.accounts;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/**
 * One OAuth authorization-code grant in flight (UC-02 third slice, Flyway V23,
 * ADR-006/ADR-007/ADR-013). {@code workspaceId} is the binding that decides where the
 * credentials land — the callback resolves the workspace from this row, never from the
 * URL, so a tab switch cannot retarget the grant. {@code stateHash} stores only the
 * SHA-256 of the random state token; {@code usedAt} makes the callback single-use via a
 * conditional claim, and {@code expiresAt} bounds the lifetime (10 minutes by default).
 * The app {@code clientSecret} is sealed with AAD bound to workspace + platform + state
 * hash (ADR-007) and never rendered.
 */
@Table("oauth_grant")
public record OAuthGrant(@Id @Column("id") Long id, @Column("workspace_id") Long workspaceId,
		@Column("platform") String platform, @Column("host") String host, @Column("state_hash") String stateHash,
		@Column("client_id") String clientId, @Column("secret_cipher") String secretCipher,
		@Column("secret_nonce") String secretNonce, @Column("secret_key_id") String secretKeyId,
		@Column("redirect_uri") String redirectUri, @Column("created_at") OffsetDateTime createdAt,
		@Column("expires_at") OffsetDateTime expiresAt, @Column("used_at") OffsetDateTime usedAt) {
}
