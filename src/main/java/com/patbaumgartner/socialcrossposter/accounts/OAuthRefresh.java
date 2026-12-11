package com.patbaumgartner.socialcrossposter.accounts;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Refresh material of one OAuth-connected {@link Connection} (UC-02 fifth slice — token
 * refresh, Flyway V24, ADR-006/ADR-007/ADR-013). One row per connection; {@code host} and
 * {@code clientId} are not secret, while {@code refreshCipher} seals a small JSON blob
 * {@code {"clientSecret":...,"refreshToken":...}} with AAD bound to
 * {@code workspace:platform:principal:oauth-refresh} (ADR-007) — never rendered, redacted
 * in the export by column name.
 */
@Table("oauth_refresh")
public record OAuthRefresh(@Id @Column("id") Long id, @Column("workspace_id") Long workspaceId,
		@Column("connection_id") Long connectionId, @Column("platform") String platform, @Column("host") String host,
		@Column("client_id") String clientId, @Column("refresh_cipher") String refreshCipher,
		@Column("refresh_nonce") String refreshNonce, @Column("refresh_key_id") String refreshKeyId,
		@Column("created_at") OffsetDateTime createdAt, @Column("updated_at") OffsetDateTime updatedAt) {

	/**
	 * Minimal JSON for the sealed blob (no Jackson by decision): escapes the two secrets.
	 */
	public static String blobJson(String clientSecret, String refreshToken) {
		return "{\"clientSecret\":\"" + escape(clientSecret) + "\",\"refreshToken\":\"" + escape(refreshToken) + "\"}";
	}

	private static String escape(String value) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; value != null && i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (c < 0x20) {
						sb.append(String.format("\\u%04x", (int) c));
					}
					else {
						sb.append(c);
					}
				}
			}
		}
		return sb.toString();
	}

}
