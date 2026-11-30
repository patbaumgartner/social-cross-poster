package com.patbaumgartner.socialcrossposter.ai;

import java.util.List;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface AiRequestRepository extends CrudRepository<AiRequest, Long> {

	List<AiRequest> findAllByWorkspaceId(Long workspaceId);

	/** Open reservations still consuming budget (RESERVED/DISPATCHED/UNKNOWN). */
	@Query("SELECT COALESCE(SUM(reserved_cents), 0) FROM ai_request WHERE workspace_id = :workspaceId"
			+ " AND status IN ('RESERVED', 'DISPATCHED', 'UNKNOWN')")
	long sumReservedOpen(@Param("workspaceId") Long workspaceId);

	/** Open requests (RESERVED/DISPATCHED) — the per-workspace concurrency bound. */
	@Query("SELECT COUNT(*) FROM ai_request WHERE workspace_id = :workspaceId AND status IN ('RESERVED', 'DISPATCHED')")
	long countOpen(@Param("workspaceId") Long workspaceId);

	/** Settled actual cost (COMPLETED/FAILED). */
	@Query("SELECT COALESCE(SUM(actual_cents), 0) FROM ai_request WHERE workspace_id = :workspaceId"
			+ " AND status IN ('COMPLETED', 'FAILED')")
	long sumActualSettled(@Param("workspaceId") Long workspaceId);

	/**
	 * Test/maintenance helper: removes all AI requests of a workspace by slug;
	 * workspace-scoped FK rows must be cleared first by the caller.
	 */
	@Transactional
	@Modifying
	@Query("DELETE FROM ai_request WHERE workspace_id IN (SELECT id FROM workspace WHERE slug = :slug)")
	long deleteByWorkspaceSlug(@Param("slug") String slug);

}
