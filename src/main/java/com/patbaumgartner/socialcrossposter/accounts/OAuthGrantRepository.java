package com.patbaumgartner.socialcrossposter.accounts;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface OAuthGrantRepository extends CrudRepository<OAuthGrant, Long> {

	Optional<OAuthGrant> findByStateHash(String stateHash);

	/**
	 * Single-use claim of a grant (UC-02 OAuth callback): sets {@code usedAt} exactly
	 * once. Returns 1 for exactly one winner — a replayed or raced callback gets 0 and
	 * fails closed.
	 */
	@Transactional
	@Modifying
	@Query("UPDATE oauth_grant SET used_at = :now WHERE id = :id AND used_at IS NULL")
	int claim(@Param("id") Long id, @Param("now") OffsetDateTime now);

	/** Best-effort cleanup of expired grants (called when a new flow starts). */
	@Transactional
	@Modifying
	@Query("DELETE FROM oauth_grant WHERE expires_at < :now")
	int deleteExpired(@Param("now") OffsetDateTime now);

}
