package com.patbaumgartner.socialcrossposter.content;

import java.util.List;
import java.util.Optional;

import org.springframework.data.repository.CrudRepository;

public interface PostRevisionRepository extends CrudRepository<PostRevision, Long> {

	Optional<PostRevision> findByIdAndWorkspaceId(Long id, Long workspaceId);

	Optional<PostRevision> findByIdAndWorkspaceIdAndPostId(Long id, Long workspaceId, Long postId);

	List<PostRevision> findAllByPostIdOrderByRevisionNoAsc(Long postId);

	Optional<PostRevision> findTopByPostIdOrderByRevisionNoDesc(Long postId);

	/**
	 * The immutable revision with a given number (UC-16: the base revision of a
	 * suggestion).
	 */
	Optional<PostRevision> findByPostIdAndRevisionNo(Long postId, int revisionNo);

}
