package com.patbaumgartner.socialcrossposter.media;

import java.time.OffsetDateTime;

import org.springframework.data.annotation.Id;

/**
 * One media asset attached to one revision at a position with a mandatory local alt text
 * Links belong to the revision; amending them is allowed only on the post's current
 * revision so older revisions stay immutable.
 */
public record RevisionMedia(@Id Long id, Long workspaceId, Long revisionId, Long mediaId, Integer position,
		String altText, OffsetDateTime createdAt) {
}
