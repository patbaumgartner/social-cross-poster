package com.patbaumgartner.socialcrossposter.ai;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface AiSuggestionRepository extends CrudRepository<AiSuggestion, Long> {

	Optional<AiSuggestion> findByIdAndWorkspaceId(Long id, Long workspaceId);

	List<AiSuggestion> findAllByWorkspaceId(Long workspaceId);

	List<AiSuggestion> findAllByWorkspaceIdAndStatusOrderByCreatedAtDesc(Long workspaceId, String status);

	List<AiSuggestion> findAllByWorkspaceIdAndBasePostIdAndStatusOrderByCreatedAtDesc(Long workspaceId, Long basePostId,
			String status);

	/**
	 * Test/maintenance helper: removes all AI suggestions of a workspace by slug;
	 * workspace-scoped FK rows must be cleared first by the caller.
	 */
	@Transactional
	@Modifying
	@Query("DELETE FROM ai_suggestion WHERE workspace_id IN (SELECT id FROM workspace WHERE slug = :slug)")
	long deleteByWorkspaceSlug(@Param("slug") String slug);

}
